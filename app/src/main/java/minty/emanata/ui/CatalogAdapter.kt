package minty.emanata.ui

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import minty.emanata.R
import minty.emanata.catalog.CatalogEntry
import minty.emanata.catalog.CatalogThumbs
import minty.emanata.catalog.Closed
import minty.emanata.util.Locales

/**
 * The cells of the catalog screen: each entry's cover from [thumbs], its title, and what it
 * holds, under headings where the list is in groups; then a foot ([Foot]) telling how the list goes on. A cover is asked for while its cell
 * is bound, in [scope], and given up when the cell leaves.
 */
class CatalogAdapter(
    private val scope: CoroutineScope,
    private val thumbs: CatalogThumbs,
    private val onOpen: (CatalogEntry) -> Unit,
    private val onMenu: (CatalogEntry) -> Unit,
    private val onRetry: () -> Unit
) : ListAdapter<CatalogAdapter.Row, RecyclerView.ViewHolder>(SAME) {

    /** What follows the entries. */
    enum class Foot { LOADING, FAILED, CUT, HELD }

    /** One cell, an [entry], or the [foot]. */
    data class Row(val entry: CatalogEntry?, val foot: Foot? = null)

    /** The size of a cell's cover in pixels, for cells made from now on. */
    var coverWidth = 0
    var coverHeight = 0

    private class Cell(view: View) : RecyclerView.ViewHolder(view) {
        val cover: ImageView = view.findViewById(R.id.catalog_cover)
        val placeholder: ImageView = view.findViewById(R.id.catalog_placeholder)
        val closed: TextView = view.findViewById(R.id.catalog_closed)
        val title: TextView = view.findViewById(R.id.catalog_title)
        val detail: TextView = view.findViewById(R.id.catalog_detail)
        var job: Job? = null
    }

    private class HeadingCell(val text: TextView) : RecyclerView.ViewHolder(text)

    private class FootCell(view: View) : RecyclerView.ViewHolder(view) {
        val progress: ProgressBar = view.findViewById(R.id.catalog_more_progress)
        val text: TextView = view.findViewById(R.id.catalog_more_text)
        val retry: Button = view.findViewById(R.id.catalog_more_retry)
    }

    /** True once the rows of the last [show] are in: they are compared with the old ones off the main thread. */
    var settled = true
        private set

    /** Shows [entries], then [foot]. */
    fun show(entries: List<CatalogEntry>, foot: Foot?, done: () -> Unit = {}) {
        settled = false
        submitList(entries.map { Row(it) } + listOfNotNull(foot?.let { Row(null, it) })) {
            settled = true
            done()
        }
    }

    /** True for the foot at [position], which takes a whole row. */
    fun isFoot(position: Int): Boolean = position in 0 until itemCount && getItem(position).foot != null

    /** Whether a copy of a book is on the device. */
    private var copied: (CatalogEntry.Book) -> Boolean = { false }

    /** Marks the books [copied] tells of as downloaded. */
    fun markCopies(copied: (CatalogEntry.Book) -> Boolean) {
        this.copied = copied
        notifyItemRangeChanged(0, itemCount, MARKS)
    }

    /** True for a row that takes the whole width: a heading or the foot. */
    fun isWide(position: Int): Boolean = isFoot(position) || position in 0 until itemCount && getItem(position).entry is CatalogEntry.Heading

    /** Asks for the covers not shown yet again: the network rules, or the network, may have changed. */
    fun retryCovers() = notifyItemRangeChanged(0, itemCount, COVERS)

    override fun getItemViewType(position: Int): Int =
        if (isFoot(position)) R.layout.item_catalog_more else if (isWide(position)) R.layout.item_catalog_heading else R.layout.item_catalog

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(viewType, parent, false)
        if (viewType == R.layout.item_catalog_more) return FootCell(view)
        if (viewType == R.layout.item_catalog_heading) return HeadingCell(view as TextView)
        view.findViewById<View>(R.id.catalog_cover_box).layoutParams.height = coverHeight
        return Cell(view)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = getItem(position)
        if (holder is FootCell) return bindFoot(holder, row.foot!!)
        val entry = row.entry!!
        if (holder is HeadingCell) return bindHeading(holder.text, entry as CatalogEntry.Heading)
        holder as Cell
        holder.title.text = entry.title
        holder.detail.text = detailOf(holder.itemView, entry)
        holder.detail.isVisible = holder.detail.text.isNotEmpty()
        bindMark(holder, entry)
        holder.placeholder.setImageResource(if (entry is CatalogEntry.Place && !entry.item) R.drawable.ic_folder else R.drawable.ic_auto_stories)
        holder.itemView.setOnClickListener { onOpen(entry) }
        holder.itemView.setOnLongClickListener {
            onMenu(entry)
            true
        }
        bindCover(holder, entry)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: List<Any>) {
        if (payloads.isEmpty()) return onBindViewHolder(holder, position)
        if (holder is Cell && MARKS in payloads) getItem(position).entry?.let { bindMark(holder, it) }
        if (holder is Cell && COVERS in payloads && holder.job?.isActive != true && holder.cover.drawable == null) getItem(position).entry?.let { bindCover(holder, it) }
    }

    private fun bindHeading(text: TextView, entry: CatalogEntry.Heading) {
        text.text = entry.title
        text.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (entry.ref != null) R.drawable.ic_chevron_right else 0, 0)
        if (entry.ref != null) text.setOnClickListener { onOpen(entry) } else text.setOnClickListener(null)
        text.isClickable = entry.ref != null
    }

    /** Says over the cover that a book is downloaded, or why it cannot be read. */
    private fun bindMark(holder: Cell, entry: CatalogEntry) {
        val book = entry as? CatalogEntry.Book
        val mark = when {
            book == null -> null
            copied(book) -> R.string.catalog_downloaded
            book.book.closed == Closed.LENDING -> R.string.catalog_lent
            book.book.closed == Closed.PRIVATE -> R.string.catalog_private
            else -> null
        }
        holder.closed.isVisible = mark != null
        if (mark != null) holder.closed.setText(mark)
    }

    private fun bindCover(holder: Cell, entry: CatalogEntry) {
        holder.job?.cancel()
        val address = entry.cover
        val now = address?.let { thumbs.shown(it, coverWidth, coverHeight) }
        showCover(holder, now)
        if (address == null || now != null) return
        holder.job = scope.launch { thumbs.load(address, coverWidth, coverHeight)?.let { showCover(holder, it) } }
    }

    private fun showCover(holder: Cell, bitmap: Bitmap?) {
        if (bitmap == null) holder.cover.setImageDrawable(null) else holder.cover.setImageBitmap(bitmap)
        holder.placeholder.isVisible = bitmap == null
    }

    /** What [entry] holds: a collection its items, a book its pages; and what its catalog tells of it. */
    private fun detailOf(view: View, entry: CatalogEntry): String {
        val res = view.resources
        return when (entry) {
            is CatalogEntry.Place -> listOfNotNull(entry.items.takeIf { it >= 0 }?.let { countOf(view, it) }, entry.detail).joinToString(" · ")
            is CatalogEntry.Book -> entry.book.pages?.count?.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.pages_count, it, it) }.orEmpty()
            is CatalogEntry.Heading -> ""
        }
    }

    private fun bindFoot(holder: FootCell, foot: Foot) {
        holder.progress.isVisible = foot == Foot.LOADING
        holder.text.isVisible = foot != Foot.LOADING
        holder.retry.isVisible = foot == Foot.FAILED || foot == Foot.HELD
        holder.retry.setText(if (foot == Foot.HELD) R.string.catalog_look_on else R.string.retry)
        holder.retry.setOnClickListener { onRetry() }
        val count = Locales.count(holder.itemView.resources, itemCount - 1L)
        holder.text.text = when (foot) {
            Foot.CUT -> holder.itemView.context.getString(R.string.catalog_cut, count)
            Foot.HELD -> holder.itemView.context.getString(R.string.catalog_held)
            else -> holder.itemView.context.getString(R.string.catalog_more_failed)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder !is Cell) return
        holder.job?.cancel()
        holder.cover.setImageDrawable(null)
    }

    companion object {
        private val COVERS = Any()
        private val MARKS = Any()

        /** "12 items", the number written as the language writes it. */
        fun countOf(view: View, count: Long): String =
            view.resources.getQuantityString(R.plurals.catalog_items, count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), Locales.count(view.resources, count))

        private val SAME = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(a: Row, b: Row): Boolean = keyOf(a) == keyOf(b)

            override fun areContentsTheSame(a: Row, b: Row): Boolean = a == b && a.foot != Foot.CUT

            private fun keyOf(row: Row): Any = when (val e = row.entry) {
                null -> "foot"
                is CatalogEntry.Place -> e.ref
                is CatalogEntry.Heading -> e
                is CatalogEntry.Book -> e.folder to e.book.name
            }
        }
    }
}
