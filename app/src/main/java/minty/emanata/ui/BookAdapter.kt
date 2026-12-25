package minty.emanata.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import minty.emanata.R
import minty.emanata.data.BookEntry
import minty.emanata.data.CoverShape
import minty.emanata.data.DetailDisplay
import minty.emanata.data.Presence
import minty.emanata.data.Library
import minty.emanata.data.ListDensity
import minty.emanata.data.TitleDisplay
import minty.emanata.data.EntryType
import minty.emanata.data.Prefs
import minty.emanata.data.Thumbs
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetWork
import minty.emanata.net.Remotes
import minty.emanata.reader.NameCharset
import minty.emanata.util.AppDispatchers
import minty.emanata.util.FileUtils
import minty.emanata.util.ReadProbes
import minty.emanata.util.Timing
import minty.emanata.util.listed
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.imageview.ShapeableImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.WeakHashMap
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

/** How rows look beyond grid or list: list thumbnail size, thumbnail shape, titles and details. */
data class RowOptions(
    val density: ListDensity = ListDensity.NORMAL,
    val shape: CoverShape = CoverShape.STANDARD,
    val title: TitleDisplay = TitleDisplay.DOUBLE,
    val detail: DetailDisplay = DetailDisplay.COMFORTABLE,
    /** Space between grid cells, in dp. */
    val spacing: Int = Prefs.COVER_SPACING_DEFAULT
)

/**
 * Library rows. Each entry shows a cover thumbnail (page 1 for books, first image
 * for folders), its name, a size/pages subtitle, a progress badge and — only for
 * favorites — a star. Tapping a visible star removes the favorite; adding one
 * is done from the selection bar. Selected rows are tinted ([isSelected]).
 */
class BookAdapter(
    grid: Boolean,
    private val prefs: Prefs,
    private val onClick: (BookEntry) -> Unit,
    private val onLongClick: (BookEntry) -> Unit,
    private val onStarClick: (BookEntry) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** Grid cells or list rows; switching rebinds every row with the other layout. */
    var grid: Boolean = grid
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** Called with the cover size (width, height) each grid cell asks a cover at. */
    var onGridCover: ((Int, Int) -> Unit)? = null

    /** Rebinds every row when it changes. */
    var options = RowOptions()
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** Grid cell width; 0 until the list is measured. */
    var cellWidth: Int = 0
        private set

    /** Grid cell height from the "Grid rows" setting; 0 keeps the fixed cover height. */
    var cellHeight: Int = 0
        private set

    /** Sets the grid cell size; a change rebinds the grid, whose covers follow the new view size. */
    fun setCellSize(width: Int, height: Int) {
        if (width == cellWidth && height == cellHeight) return
        cellWidth = width
        cellHeight = height
        if (grid) notifyDataSetChanged()
    }

    /** [BookEntry] and [SectionRow] rows, after the header. */
    private val items = ArrayList<Any>()

    /** Tapped a section header. */
    var onSectionClick: ((SectionRow) -> Unit)? = null

    /** True for an entry selected: its row is tinted with the theme's primary color, no check mark. */
    var isSelected: (BookEntry) -> Boolean = { false }

    /** Re-tints every row after the selection changed, touching nothing else. */
    fun selectionChanged() = notifyItemRangeChanged(0, itemCount, SELECTION)

    /** The entries listed, in order, without headers. */
    fun entries(): List<BookEntry> = items.filterIsInstance<BookEntry>()
    private val scope = CoroutineScope(SupervisorJob() + AppDispatchers.main)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Moves every scrolling title in sync; made once the list is known. */
    private var clock: TitleClock? = null

    /** Titles wait while the screen is hidden. */
    var stopped = false
        set(value) {
            field = value
            clock?.stopped = value
        }

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            clock?.scrolling = newState != RecyclerView.SCROLL_STATE_IDLE
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        val speed = TitleMotion.SPEED_DP_PER_S * recyclerView.resources.displayMetrics.density / 1000f
        if (clock == null) clock = TitleClock(speed).also { it.stopped = stopped }
        recyclerView.addOnScrollListener(scrollListener)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        recyclerView.removeOnScrollListener(scrollListener)
        super.onDetachedFromRecyclerView(recyclerView)
    }

    /** Caps concurrent covers being made; a row scrolled away before its turn is never made. Cached covers skip it. */
    private val gate = Semaphore(THUMB_THREADS)

    /** Where covers are made ([gated]), apart from the loads asking for them. */
    private val makers = CoroutineScope(SupervisorJob() + AppDispatchers.io)

    /**
     * What [make] gives, made with one of the [gate]'s places. Canceled, the load gives its
     * place back at once, as one stuck on a slow share would hold it, while [make], told so
     * by its argument, stops at its next step.
     */
    private suspend fun <T> gated(make: (canceled: () -> Boolean) -> T): T {
        val asker = coroutineContext.job
        gate.acquire()
        try {
            return makers.async {
                // A load canceled while it waited for its place makes nothing.
                asker.ensureActive()
                make { !asker.isActive }
            }.await()
        } finally {
            // A canceled load's place is given back once the others are canceled too ([cancelCovers]), so none takes it.
            if (asker.isActive) gate.release() else mainHandler.post { gate.release() }
        }
    }

    /** Where covers come from; tests stand in their own. */
    var covers: CoverSource = CoverSource.THUMBS

    /** Cover loads running or waiting, with the row each is for. */
    private val loads = HashMap<Job, BookHolder>()

    /** True while a cover is looked up or made, one told to stop included until it has; tests wait for none. */
    internal val coversBusy: Boolean
        get() = scope.coroutineContext.job.children.any { !it.isCompleted } || makers.coroutineContext.job.children.any { !it.isCompleted }

    /**
     * Set by [cancelCovers] until the next [submit]: rows still shown ask for no cover (the
     * new tab's view may redraw them meanwhile), and the next list redraws every row, so
     * each asks anew.
     */
    private var redrawAll = false

    /**
     * Drops every cover load running or waiting: the screen moves to another tab or folder,
     * whose covers go first. One being made stops at its next step. Until the next list
     * ([submit]) no cover is asked for; then rows ask anew, and covers already drawn stay.
     */
    fun cancelCovers() {
        // A load not started yet ends, and leaves [loads], within cancel().
        for ((job, holder) in loads.toList()) {
            job.cancel()
            if (holder.job === job) holder.requested = 0L
        }
        loads.clear()
        redrawAll = true
    }

    /**
     * Covers of layered images stay at their first layer ([CoverSource.loadFirst]), as battery
     * saver may ask ([minty.emanata.data.Thrift]). A change asks every row again:
     * turned off, quick covers are replaced by full ones.
     */
    var firstLayerOnly: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** Left out of the titles that start with it: the series name inside a Set. A change redraws every row. */
    var titlePrefix: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** Path to draw a focus ring around, used after "open file location". A change redraws every row. */
    var highlightPath: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /**
     * Optional first row of the list — currently only the "Recent" shortcut. Two are equal
     * when they look the same: what a tap does is not compared.
     */
    class Header(
        val title: String,
        val subtitle: String,
        val iconRes: Int,
        val onClick: () -> Unit
    ) {
        override fun equals(other: Any?): Boolean =
            other is Header && other.title == title && other.subtitle == subtitle && other.iconRes == iconRes

        override fun hashCode(): Int = (title.hashCode() * 31 + subtitle.hashCode()) * 31 + iconRes
    }

    /**
     * A header occupies position 0, so every entry shifts down by this much. Only a header
     * that looks different redraws its row; a tap always runs the latest one's action.
     */
    var header: Header? = null
        set(value) {
            val old = field
            field = value
            when {
                old == value -> Unit
                old == null -> notifyItemInserted(0).also { onRowsMoved() }
                value == null -> notifyItemRemoved(0).also { onRowsMoved() }
                else -> notifyItemChanged(0)
            }
        }

    /** Called when rows come, go or change places: a position names another row after. */
    var onRowsMoved: () -> Unit = {}

    val itemOffset: Int get() = if (header != null) 1 else 0

    /**
     * Shows [list]: [BookEntry] rows, optionally between [SectionRow] headers. When the rows
     * are the same as shown, in the same order, only those that changed are redrawn, and
     * of those whose cover stays ([coverId]) only the text: facts found later (page counts,
     * read marks) never reload or blank a cover. A book whose cover changes, by its entry or
     * by what the library keeps for it (a cover page given, pages hidden), is redrawn in the
     * same view, its old cover shown until the new one is drawn.
     */
    fun submit(list: List<Any>) {
        val old = ArrayList(items)
        val oldCovers = ArrayList(shownCovers)
        items.clear()
        items.addAll(list)
        shownCovers.clear()
        val ids = CoverIds()
        list.mapTo(shownCovers) { (it as? BookEntry)?.let(ids::of) }
        val same = RowChanges.sameRows(old, list)
        if (!same) onRowsMoved()
        if (redrawAll || !same) {
            redrawAll = false
            notifyDataSetChanged()
            return
        }
        for (i in list.indices) {
            val before = old[i]
            val now = list[i]
            val sameCover = oldCovers.getOrNull(i) == shownCovers[i]
            if (before == now && sameCover) continue
            val payload = when {
                before !is BookEntry || now !is BookEntry -> null
                sameCover -> DETAILS
                else -> COVER
            }
            notifyItemChanged(i + itemOffset, payload)
        }
    }

    /** The [coverId] of each row as last submitted; null for a section. */
    private val shownCovers = ArrayList<String?>()

    /** Pages hidden in each book, as covers skip them ([Thumbs.hiddenTag]). */
    var hiddenPages: () -> Library.Hidden = { Library.Hidden(emptyMap(), emptyMap(), emptyMap()) }

    private fun coverId(item: BookEntry): String = CoverIds().of(item)

    /** What the covers of all rows go by, read once for a whole list. */
    private inner class CoverIds {
        private val hidden = hiddenPages()
        private val style = prefs.coverStyleKey()
        private val charset = prefs.charset
        private val thumbnails = prefs.thumbnails

        /**
         * Everything the cover of [item] is made from: two entries with the same id show the same
         * cover.
         */
        fun of(item: BookEntry): String =
            "${item.path}|${item.size}|${item.lastModified}|${item.isDir}|${item.type}|" +
                "${item.bookmarkPage}${Thumbs.hiddenTag(item, hidden)}|$style|${NameCharset.forBook(item.id, charset)}|$thumbnails|${Remotes.thumbnails(item.path)}|$firstLayerOnly"
    }

    init {
        setHasStableIds(true)
        // A place given back to the list waits for its rows: laid out empty, the list would drop it.
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    /** The header, each section and each entry ([RowChanges.keyOf]) keep their id, so rows keep their views through a refresh. */
    override fun getItemId(position: Int): Long {
        if (position == 0 && header != null) return HEADER_ID
        return when (val row = items[position - itemOffset]) {
            is SectionRow -> SECTION_ID - row.kind.ordinal
            is BookEntry -> RowChanges.idOf(row)
            else -> RecyclerView.NO_ID
        }
    }

    /** True for rows that span the whole grid width: the header and section headers. */
    fun isFullWidth(position: Int): Boolean =
        (position == 0 && header != null) || items.getOrNull(position - itemOffset) is SectionRow

    /** The entry at adapter [position], or null for a header or section row. */
    fun entryAt(position: Int): BookEntry? = items.getOrNull(position - itemOffset) as? BookEntry

    /** Adapter position of the entry at [path], or -1. */
    fun positionOf(path: String): Int {
        val i = items.indexOfFirst { it is BookEntry && it.path == path }
        return if (i < 0) -1 else i + itemOffset
    }

    /** Adapter position of the entry with key [key] ([RowChanges.keyOf]), or -1. */
    fun positionOfKey(key: String): Int {
        val i = items.indexOfFirst { it is BookEntry && RowChanges.keyOf(it) == key }
        return if (i < 0) -1 else i + itemOffset
    }

    /** The cover drawn in [recycler]'s row of the book at [path], when that row is on screen with one; null otherwise. */
    fun shownCover(recycler: RecyclerView, path: String): Bitmap? {
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i)) as? BookHolder ?: continue
            if (holder.entry?.path != path || (holder.drawn == null && holder.quick == null)) continue
            return (holder.thumb.drawable as? BitmapDrawable)?.bitmap
        }
        return null
    }

    class BookHolder(view: View) : RecyclerView.ViewHolder(view) {
        val card: MaterialCardView? = view as? MaterialCardView
        val cover: CoverFrame? = view.findViewById(R.id.cover)
        val box: CoverBox = view.findViewById(R.id.box)
        val thumb: ShapeableImageView = view.findViewById(R.id.thumb)
        val placeholder: ImageView = view.findViewById(R.id.placeholder)
        val badge: TextView = view.findViewById(R.id.badge)
        val title: TitleView = view.findViewById(R.id.title)
        val subtitle: TextView = view.findViewById(R.id.subtitle)
        val star: ImageView = view.findViewById(R.id.star)
        val offline: ImageView = view.findViewById(R.id.offline)

        /** All the card shows, faint for a missing item (the item animator owns the row's own alpha). */
        val body: View = (view as ViewGroup).getChildAt(0)

        /** The card's own color, shown while not selected. */
        val cardColor: ColorStateList? = card?.cardBackgroundColor
        var job: Job? = null

        /** The entry bound here, and the cover size last requested for it (width in the high half). */
        var entry: BookEntry? = null
        var requested = 0L

        /** True when the last request ran off screen with its cover held back: attaching asks again. */
        var heldOffScreen = false

        /** The [coverId] of the entry bound here, of the cover drawn, if any, and of a quick cover drawn until it is. */
        var wanted: String? = null
        var drawn: String? = null
        var quick: String? = null
    }

    class SectionHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.title)
        val count: TextView = view.findViewById(R.id.count)
        val spinner: View = view.findViewById(R.id.spinner)
        val chevron: ImageView = view.findViewById(R.id.chevron)
    }

    class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.title)
        val subtitle: TextView = view.findViewById(R.id.subtitle)
        val icon: ImageView = view.findViewById(R.id.placeholder)

        /** The card's own color. */
        val cardColor: ColorStateList? = (view as? MaterialCardView)?.cardBackgroundColor
    }

    override fun getItemViewType(position: Int): Int = when {
        position == 0 && header != null -> VIEW_HEADER
        items[position - itemOffset] is SectionRow -> VIEW_SECTION
        grid -> VIEW_GRID
        else -> VIEW_LIST
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val context = parent.context
        val layout = when (viewType) {
            VIEW_HEADER -> R.layout.item_book_header
            VIEW_SECTION -> R.layout.item_section
            VIEW_GRID -> R.layout.item_book_grid
            else -> R.layout.item_book_list
        }
        val view = LayoutInflater.from(context).inflate(layout, parent, false)
        if (viewType == VIEW_HEADER) return HeaderHolder(view)
        if (viewType == VIEW_SECTION) return SectionHolder(view)
        val holder = BookHolder(view)
        holder.thumb.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) requestCover(holder)
        }
        return holder
    }

    override fun getItemCount(): Int = items.size + itemOffset

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        val row = items.getOrNull(position - itemOffset)
        if (holder is BookHolder && row is BookEntry && payloads.isNotEmpty() && payloads.all { it == DETAILS || it == COVER || it == SELECTION }) {
            when {
                COVER in payloads -> bindBook(holder, row)
                DETAILS in payloads -> bindDetails(holder, row)
                else -> applySelected(holder, row)
            }
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is HeaderHolder) {
            val h = header ?: return
            holder.cardColor?.let { (holder.itemView as MaterialCardView).setCardBackgroundColor(veiled(it)) }
            holder.title.text = h.title
            holder.subtitle.text = h.subtitle
            holder.subtitle.visibility = if (h.subtitle.isEmpty()) View.GONE else View.VISIBLE
            holder.icon.setImageResource(h.iconRes)
            holder.itemView.setOnClickListener { header?.onClick?.invoke() }
            return
        }
        val row = items[position - itemOffset]
        if (holder is SectionHolder && row is SectionRow) {
            holder.title.text = row.title
            @SuppressLint("SetTextI18n") // A plain count.
            holder.count.text = row.count.toString()
            holder.spinner.visibility = if (row.loading) View.VISIBLE else View.GONE
            holder.chevron.rotation = if (row.collapsed) 0f else 90f
            holder.itemView.contentDescription = listOf(row.title, holder.count.text).listed(holder.itemView.context)
            ViewCompat.setStateDescription(holder.itemView, holder.itemView.context.getString(if (row.collapsed) R.string.section_collapsed else R.string.section_expanded))
            holder.itemView.setOnClickListener { onSectionClick?.invoke(row) }
            return
        }
        bindBook(holder as BookHolder, row as BookEntry)
    }

    /**
     * Binds [item] to [holder]. A cover already drawn there for the same [coverId] stays as it
     * is (a refresh, a re-sort); one of the same book stays until its new cover replaces it
     * (another cover style, a cover page given); else the type icon stands in until the cover is loaded.
     */
    private fun bindBook(holder: BookHolder, item: BookEntry) {
        val before = holder.entry?.path
        val id = coverId(item)
        val keep = holder.wanted == id
        if (!keep) holder.job?.cancel()
        holder.wanted = id

        bindDetails(holder, item)
        if (grid) sizeCell(holder) else sizeThumb(holder)

        val icon = EntryIcons.iconFor(item)
        holder.placeholder.setImageResource(icon)
        tintDropped(holder, item)
        if (holder.drawn != id && holder.quick != id) {
            holder.drawn = null
            holder.quick = null
            if (before != item.path || !prefs.thumbnails) clearCover(holder)
        }
        // The cover is requested at its view's exact size, once that is laid out.
        if (!keep) holder.requested = 0L
        // At once when nothing about the cell changed, else after its next layout.
        if (!holder.itemView.isLayoutRequested) requestCover(holder)
        mainHandler.post { requestCover(holder) }
    }

    /** Everything of [item] in [holder] but its cover: title, details, star, badge, highlight and taps. */
    private fun bindDetails(holder: BookHolder, item: BookEntry) {
        val context = holder.itemView.context
        holder.entry = item
        val mode = TitleMotion.effective(options.title, ValueAnimator.areAnimatorsEnabled())
        holder.title.mode = mode
        holder.title.reserve = grid
        holder.title.clock = clock
        holder.title.text = item.label?.let { LibraryOrder.labelText(context, it) } ?: shortName(item)
        val missing = item.presence == Presence.MISSING
        val note = if (missing) context.getString(R.string.presence_missing) else null
        // Dropped shows in the detail modes; the tint, and the cover's description, tell it with details hidden.
        val notes = DetailText.notes(note, if (item.dropped) context.getString(R.string.dropped_note) else null)
        // Empty while unknown: grid cells still hold its line so covers stay even.
        val dense = when {
            options.detail == DetailDisplay.DENSE -> fitting(context.resources, holder.title::measureDetail, denseForms(context, notes, item)).ifEmpty { if (grid) "" else null }
            // Hidden details still say an item is missing.
            else -> note.takeIf { options.detail == DetailDisplay.HIDDEN }
        }
        holder.title.detail = dense
        holder.title.visibility = if (mode == TitleDisplay.HIDDEN && dense == null) View.GONE else View.VISIBLE
        val comfortable = options.detail == DetailDisplay.COMFORTABLE
        val subtitle = if (!comfortable) "" else fitting(context.resources, holder.subtitle.paint::measureText, subtitleForms(context, notes, item))
        holder.subtitle.text = subtitle
        holder.subtitle.visibility = when {
            subtitle.isNotEmpty() -> View.VISIBLE
            // The same text height in every cell keeps the covers of a row equal (titles reserve their lines).
            grid && cellHeight > 0 && comfortable -> View.INVISIBLE
            else -> View.GONE
        }

        holder.star.visibility = if (item.favorite) View.VISIBLE else View.GONE
        holder.star.setOnClickListener { onStarClick(item) }
        holder.offline.visibility = if (item.presence == Presence.UNREACHABLE) View.VISIBLE else View.GONE
        // A missing item shows faint; an unreachable one keeps its contrast.
        holder.body.alpha = if (missing) MISSING_ALPHA else 1f
        tintDropped(holder, item)

        bindBadge(holder.badge, item)
        applyHighlight(holder, item)
        applySelected(holder, item)

        holder.itemView.setOnClickListener { onClick(item) }
        holder.itemView.setOnLongClickListener { onLongClick(item); true }
    }

    /**
     * A Dropped book's cover, half covered by its dark red role ([R.attr.colorDropped]), and its
     * type icon in that red; others as they are. The cover reads the title to screen readers where
     * none shows, and "Dropped" while the details, which say it too, are hidden.
     */
    private fun tintDropped(holder: BookHolder, item: BookEntry) {
        val context = holder.itemView.context
        val dropped = if (item.dropped) MaterialColors.getColor(holder.itemView, R.attr.colorDropped) else null
        holder.thumb.colorFilter = dropped?.let { PorterDuffColorFilter(ColorUtils.setAlphaComponent(it, DROPPED_ALPHA), PorterDuff.Mode.SRC_ATOP) }
        val unseen = holder.title.text.takeIf { holder.title.visibility == View.GONE }
        val note = if (item.dropped && options.detail == DetailDisplay.HIDDEN) context.getString(R.string.dropped_note) else null
        holder.thumb.contentDescription = listOfNotNull(unseen, note).listed(context).ifEmpty { null }
        holder.placeholder.imageTintList = ColorStateList.valueOf(dropped ?: EntryIcons.tintFor(context, item))
    }

    /**
     * Loads the cover of the entry [holder] shows at the cover view's size, so it is
     * drawn 1:1. Runs after each bind and again whenever the view changes size; a
     * size already requested, or a view not laid out yet, asks for nothing. A cover
     * drawn meanwhile stays until the new one replaces it. One in memory shows at once,
     * one on disk without waiting for covers being made ([gate]).
     *
     * Covers are made in two passes: a layered cover page first gives a quick cover from its
     * first layer ([CoverSource.loadFirst]); the full one replaces it once every cover asked
     * for has had its first pass ([finishCover]). On a share set not to load thumbnails
     * ([Remotes.thumbnails]), only covers already made show; likewise while covers from shares
     * are skipped ([NetPolicy]: on a metered connection, or on a slow share for a row not on
     * screen, which asks again once attached).
     */
    private fun requestCover(holder: BookHolder) {
        // A row left over from the list before (a request posted before it changed) asks nothing.
        if (redrawAll || holder.bindingAdapterPosition == RecyclerView.NO_POSITION) return
        val item = holder.entry ?: return
        val id = holder.wanted ?: return
        val w = holder.thumb.width
        val h = holder.thumb.height
        if (!prefs.thumbnails || w <= 0 || h <= 0) return
        val size = (w.toLong() shl 32) or h.toLong()
        if (holder.requested == size) return
        holder.requested = size
        if (grid) onGridCover?.invoke(w, h)
        holder.job?.cancel()
        val appContext = holder.itemView.context.applicationContext
        val charset = prefs.charset
        val style = prefs.coverStyle
        val source = covers
        runCatching { source.inMemory(appContext, item, w, h, style) }.getOrNull()?.let {
            draw(holder, it, id)
            return
        }
        // A share set not to load thumbnails shows only covers made before.
        val makes = Remotes.thumbnails(item.path)
        val work = if (holder.itemView.isAttachedToWindow) NetWork.COVER else NetWork.COVER_OFF_SCREEN
        // Decided here, on the main thread, so a row attached while the load runs finds it ([onViewAttachedToWindow]).
        val held = makes && !NetPolicy.mayAt(work, item.path)
        holder.heldOffScreen = held && work == NetWork.COVER_OFF_SCREEN
        if (held) heldRows += holder else heldRows -= holder
        firstPasses.value++
        val job = scope.launch {
            val got = withContext(AppDispatchers.io) {
                runCatching { source.cached(appContext, item, w, h, style) }.getOrNull()?.let { Thumbs.Cover(it, full = true) }
            } ?: if (!makes || held) null else gated { canceled -> Timing.span("cover first") { runCatching { source.loadFirst(appContext, item, charset, w, h, style, canceled) }.getOrNull() } }
            if (holder.wanted != id) return@launch
            if (got == null) {
                // The same book's earlier cover stood in for one there is none of now.
                if (holder.drawn == null && holder.quick == null) clearCover(holder)
                return@launch
            }
            if (got.full) {
                draw(holder, got.bitmap, id)
                return@launch
            }
            holder.thumb.setImageBitmap(got.bitmap)
            holder.quick = id
            holder.placeholder.visibility = View.GONE
            ReadProbes.current?.cover(holder.thumb, holder.bindingAdapterPosition, exact = false)
            finishCover(holder, item, id, w, h)
        }
        track(holder, job)
        job.invokeOnCompletion { firstPasses.value-- }
    }

    /** Rows whose last cover request was held back ([NetPolicy]); [retryHeld] asks for them again. */
    private val heldRows: MutableSet<BookHolder> = Collections.newSetFromMap(WeakHashMap())

    /** Asks again for the covers held back ([NetPolicy]): the connection or a share's speed changed. */
    fun retryHeld() {
        for (holder in heldRows.toList()) {
            heldRows -= holder
            if (holder.entry == null) continue
            holder.heldOffScreen = false
            holder.requested = 0L
            requestCover(holder)
        }
    }

    /** First passes ([requestCover]) not done yet; full covers wait for none to be left. */
    private val firstPasses = MutableStateFlow(0)

    /**
     * Replaces the quick cover of [item] in [holder] by its full [w] x [h] one, once no first pass
     * is left; never while [firstLayerOnly].
     */
    private fun finishCover(holder: BookHolder, item: BookEntry, id: String, w: Int, h: Int) {
        if (firstLayerOnly) return
        val appContext = holder.itemView.context.applicationContext
        val charset = prefs.charset
        val style = prefs.coverStyle
        val source = covers
        val job = scope.launch {
            firstPasses.first { it == 0 }
            if (firstLayerOnly) return@launch
            val bitmap = gated { canceled -> Timing.span("cover full") { runCatching { source.load(appContext, item, charset, w, h, style, canceled) }.getOrNull() } }
            if (bitmap != null && holder.wanted == id) draw(holder, bitmap, id)
        }
        track(holder, job)
    }

    /** Makes [job] the cover load of [holder], dropped by [cancelCovers]. */
    private fun track(holder: BookHolder, job: Job) {
        holder.job = job
        loads[job] = holder
        job.invokeOnCompletion { loads.remove(job) }
    }

    /** Shows the type icon in [holder] instead of a cover. */
    private fun clearCover(holder: BookHolder) {
        holder.thumb.setImageDrawable(null)
        holder.placeholder.visibility = View.VISIBLE
    }

    /** Shows [bitmap], the cover with [coverId] [id], in [holder]. */
    private fun draw(holder: BookHolder, bitmap: Bitmap, id: String) {
        Timing.mark("cover drawn at ${holder.bindingAdapterPosition}")
        holder.thumb.setImageBitmap(bitmap)
        holder.drawn = id
        holder.quick = null
        holder.placeholder.visibility = View.GONE
        ReadProbes.current?.cover(holder.thumb, holder.bindingAdapterPosition, exact = true)
    }

    /** A row bound ahead of a scroll, its cover held back while off screen, asks for it now. */
    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder !is BookHolder) return
        if (holder.heldOffScreen) {
            holder.heldOffScreen = false
            holder.requested = 0L
        }
        requestCover(holder)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder !is BookHolder) return
        holder.job?.cancel()
        holder.job = null
        holder.entry = null
        holder.wanted = null
        holder.drawn = null
        holder.quick = null
        holder.heldOffScreen = false
        heldRows -= holder
        holder.thumb.setImageDrawable(null)
    }

    fun release() {
        scope.cancel()
        makers.cancel()
    }

    // ------------------------------------------------------------------ helpers

    /**
     * With a row count set, the card takes the cell height and the cover gets what
     * the text below leaves; the text keeps its size. Otherwise the cover is as tall
     * as its shape asks for the cell width (a fixed height for the cell's shape) and
     * the card wraps it. Either way the box inside is the thumbnail shape's largest fit.
     */
    private fun sizeCell(holder: BookHolder) {
        val cover = holder.cover ?: return
        val ratio = options.shape.ratio
        cover.ratio = ratio
        cover.freeHeight = cover.resources.getDimensionPixelSize(R.dimen.grid_thumb_h)
        holder.box.ratio = ratio
        val card = holder.itemView
        val cardParams = card.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val coverParams = cover.layoutParams as LinearLayout.LayoutParams
        val body = cover.parent as View
        // Neighbors' halves add up to the spacing; the list's edges get a half.
        val half = halfSpacing(card.resources)
        cardParams.setMargins(half, half, half, half)
        val rows = cellHeight > 0
        cardParams.height = if (rows) {
            cellHeight - cardParams.topMargin - cardParams.bottomMargin
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        body.layoutParams.height =
            if (rows) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        coverParams.height = if (rows) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
        coverParams.weight = if (rows) 1f else 0f
        card.layoutParams = cardParams
    }

    /** Half the space between grid cells, in pixels. */
    private fun halfSpacing(res: Resources): Int = (options.spacing * res.displayMetrics.density / 2).roundToInt()

    /** A grid cell for [naturalCell] to measure. */
    private var cellProbe: View? = null

    /**
     * The height a grid cell [width] px wide takes in [parent] on its own, its margins included,
     * and how much of its bottom is text: what every cell reserves for its title and details.
     */
    fun naturalCell(parent: ViewGroup, width: Int): Pair<Int, Int> {
        val res = parent.resources
        val probe = cellProbe ?: LayoutInflater.from(parent.context).inflate(R.layout.item_book_grid, parent, false).also { cellProbe = it }
        val margins = 2 * halfSpacing(res)
        val cover = probe.findViewById<View>(R.id.cover)
        cover.visibility = View.GONE
        val dense = options.detail == DetailDisplay.DENSE
        probe.findViewById<TitleView>(R.id.title).apply {
            mode = TitleMotion.effective(options.title, ValueAnimator.areAnimatorsEnabled())
            reserve = true
            detail = if (dense) "" else null
            visibility = if (mode == TitleDisplay.HIDDEN && !dense) View.GONE else View.VISIBLE
        }
        probe.findViewById<TextView>(R.id.subtitle).visibility = if (options.detail == DetailDisplay.COMFORTABLE) View.VISIBLE else View.GONE
        val card = (width - margins).coerceAtLeast(0)
        probe.measure(View.MeasureSpec.makeMeasureSpec(card, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        // The card pads its cover on every side; only what lies below the cover is text.
        val padding = res.getDimensionPixelSize(R.dimen.space_1)
        val height = CoverGeometry.freeHeight(card - 2 * padding, options.shape.ratio, res.getDimensionPixelSize(R.dimen.grid_thumb_h))
        return height + probe.measuredHeight + margins to probe.measuredHeight - 2 * padding + margins / 2
    }

    /** `[width, height]` of a list row's thumbnail, in dp, in [res]' window. */
    private fun listBoxDp(res: Resources): IntArray = CoverGeometry.listBoxDp(options.density, options.shape, res.configuration.screenWidthDp)

    /** A list row's thumbnail: the density's height, the thumbnail shape's width. */
    private fun sizeThumb(holder: BookHolder) {
        val box = holder.box
        val (w, h) = listBoxDp(box.resources)
        val dp = box.resources.displayMetrics.density
        val params = box.layoutParams
        val width = (w * dp).toInt()
        val height = (h * dp).toInt()
        if (params.width == width && params.height == height) return
        params.width = width
        params.height = height
        box.layoutParams = params
        // The type icon shrinks to fit the tiniest thumbnails.
        val icon = holder.placeholder.layoutParams
        icon.width = minOf((PLACEHOLDER_DP * dp).toInt(), width - (PLACEHOLDER_MARGIN_DP * dp).toInt())
        icon.height = icon.width
        holder.placeholder.layoutParams = icon
    }

    private fun shortName(item: BookEntry): String {
        val prefix = titlePrefix ?: return item.name
        return if (item.type != EntryType.IMAGE && item.name.startsWith(prefix)) item.name.substring(prefix.length) else item.name
    }

    private fun applyHighlight(holder: BookHolder, item: BookEntry) {
        val card = holder.card ?: return
        val highlighted = item.path == highlightPath
        if (highlighted) {
            card.strokeWidth = (holder.itemView.resources.displayMetrics.density * 2).toInt()
            card.strokeColor = MaterialColors.getColor(card, androidx.appcompat.R.attr.colorPrimary)
        } else {
            card.strokeWidth = 0
        }
    }

    /** How opaque cards are, 0-255: less over a background image ([LibraryBackground]). Selected ones stay opaque. */
    var cardAlpha = 255
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount, SELECTION)
        }

    private fun veiled(color: ColorStateList): ColorStateList = if (cardAlpha == 255) color else color.withAlpha(cardAlpha)

    /** Tints the row of [item] while it is selected. */
    private fun applySelected(holder: BookHolder, item: BookEntry) {
        val card = holder.card ?: return
        val base = holder.cardColor ?: return
        val selected = isSelected(item)
        holder.itemView.isSelected = selected
        if (!selected) return card.setCardBackgroundColor(veiled(base))
        val primary = MaterialColors.getColor(card, androidx.appcompat.R.attr.colorPrimary)
        card.setCardBackgroundColor(MaterialColors.layer(base.defaultColor, primary, SELECTED_TINT))
    }

    /**
     * The read or progress pill on the cover; none on bookmarks, whose page is drawn
     * there. A list thumbnail too narrow for the text gets the percentage, or a bare dot.
     */
    private fun bindBadge(badge: TextView, item: BookEntry) {
        val context = badge.context
        val hasProgress = item.pages > 0 && item.progressPage > 0
        val folderDone = item.isDir && item.childCount > 0 && item.readCount >= item.childCount
        val forms = when {
            item.bookmarkPage >= 0 -> emptyList()
            item.read || folderDone -> {
                setPill(badge, R.attr.colorRead, R.attr.colorOnRead)
                listOf(context.getString(R.string.read_badge))
            }
            hasProgress -> {
                setPill(badge, R.attr.colorInProgress, R.attr.colorOnInProgress)
                listOf(
                    context.getString(R.string.read_progress, item.progressPage + 1, item.pages),
                    context.getString(R.string.read_percent, BadgeFit.percent(item.progressPage, item.pages))
                )
            }
            else -> emptyList()
        }
        if (forms.isEmpty()) {
            badge.visibility = View.GONE
            return
        }
        badge.visibility = View.VISIBLE
        badge.text = if (grid) forms[0] else {
            val dp = context.resources.displayMetrics.density
            val margins = (badge.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.leftMargin + it.rightMargin } ?: 0
            val available = listBoxDp(context.resources)[0] * dp - margins
            val padding = badge.paddingLeft + badge.paddingRight
            BadgeFit.choose(forms, available) { badge.paint.measureText(it) + padding }
        }
    }

    private fun setPill(view: TextView, role: Int, textRole: Int) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 40f * view.resources.displayMetrics.density
            setColor(MaterialColors.getColor(view, role))
        }
        view.setTextColor(MaterialColors.getColor(view, textRole))
    }

    /** The first of [forms], longest first, [measure] finds to fit a cell in a [Compact] window's grid; the shortest when none does, the longest elsewhere. */
    private fun fitting(res: Resources, measure: (String) -> Float, forms: List<String>): String {
        if (!grid || cellWidth <= 0 || !Compact.of(res)) return forms.first()
        // Beside the texts: half the cells' spacing, the card's padding and the texts' margin.
        val beside = halfSpacing(res) + 2 * res.getDimensionPixelSize(R.dimen.space_1)
        return BadgeFit.choose(forms, cellWidth - 2f * beside, measure).ifEmpty { forms.last() }
    }

    /** What a comfortable row says under its title after [notes], then the same shorter: "142 MB · 224 pages", "142 MB · 224 p.", "224 pages", "224 p.". */
    private fun subtitleForms(context: android.content.Context, notes: String?, item: BookEntry): List<String> {
        val whole = DetailText.withNote(notes, item.subtitle ?: subtitleFor(context, item))
        if (item.isDir || item.subtitle != null || item.pages <= 0) return listOf(whole)
        val pages = context.resources.getQuantityString(R.plurals.pages_count, item.pages, item.pages)
        val short = context.getString(R.string.pages_count_short, item.pages)
        return listOf(whole, whole.removeSuffix(pages) + short, DetailText.withNote(notes, pages), DetailText.withNote(notes, short))
    }

    /** Dense details after [notes], then without the size. */
    private fun denseForms(context: android.content.Context, notes: String?, item: BookEntry): List<String> {
        val whole = DetailText.withNote(notes, DetailText.dense(item) { FileUtils.formatSize(context, it) })
        val count = DetailText.withNote(notes, DetailText.dense(item.copy(size = 0)) { "" })
        return if (count.isEmpty()) listOf(whole) else listOf(whole, count)
    }

    private fun subtitleFor(context: android.content.Context, item: BookEntry): String {
        if (item.isDir) {
            return when {
                item.childCount < 0 -> ""
                item.readCount > 0 -> context.resources.getQuantityString(R.plurals.folder_read_summary, item.childCount, item.childCount, item.readCount)
                else -> context.resources.getQuantityString(R.plurals.books_count, item.childCount, item.childCount)
            }
        }
        val pages = if (item.pages > 0) context.resources.getQuantityString(R.plurals.pages_count, item.pages, item.pages) else null
        // An item not there has no size to show.
        val size = if (item.presence != Presence.PRESENT && item.size <= 0) null else FileUtils.formatSize(context, item.size)
        return listOfNotNull(size, pages).joinToString(DetailText.SEPARATOR)
    }

    private companion object {
        /** Redraws a row's text only: its cover stays. */
        const val DETAILS = "details"

        /** Redraws a book's row in the view it is in, which keeps its cover until the new one is drawn. */
        const val COVER = "cover"

        /** Re-tints a row as it is selected or let go. */
        const val SELECTION = "selection"

        /** How opaque a missing item's row is. */
        const val MISSING_ALPHA = 0.38f

        /** How much of the Dropped red lies over a dropped book's cover: half, so the cover shows at about half brightness. */
        const val DROPPED_ALPHA = 128

        /** How much of the theme's primary color tints a selected row. */
        const val SELECTED_TINT = 0.3f
        const val HEADER_ID = Long.MIN_VALUE
        const val SECTION_ID = Long.MIN_VALUE + 16
        const val THUMB_THREADS = 3
        const val VIEW_LIST = 0
        const val VIEW_GRID = 1
        const val VIEW_HEADER = 2
        const val VIEW_SECTION = 3

        /** The type icon's size on a placeholder thumbnail, and the least room left beside it. */
        const val PLACEHOLDER_DP = 26
        const val PLACEHOLDER_MARGIN_DP = 4
    }
}
