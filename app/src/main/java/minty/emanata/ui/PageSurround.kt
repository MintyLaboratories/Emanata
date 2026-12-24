package minty.emanata.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import minty.emanata.reader.Look
import minty.emanata.reader.Oklab
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The background of a paged item for "Page colors" ([minty.emanata.data.Surround.PAGE]): a
 * gradient between the colors of the page's own [Edges], from one side of the item to the
 * other along the axis with more room, drawn only beside the pages [images] show. As the
 * item's background it moves and turns with its page. A pair takes its left color from the
 * left page and its right one from the right; its top and bottom are both pages' mixed. A
 * page not shown yet, or whose edges are not known, leaves its part undrawn; two shown as
 * one ([joined]) wait for each other.
 */
class PageSurround(private val container: ViewGroup, private val images: List<ZoomImageView>, private val joined: Boolean) : Drawable() {

    /** The mean colors along a page's sides, in OKLab `[L, a, b]`. */
    class Edges(val left: FloatArray, val top: FloatArray, val right: FloatArray, val bottom: FloatArray)

    private var edges: List<Edges?> = images.map { null }
    private var look = Look.NONE
    private val paint = Paint().apply { isDither = true }
    private var shaded: List<Any>? = null

    /** Shows the colors of [edges], one per image in screen order, null for none, through [look] as the pages are. */
    fun show(edges: List<Edges?>, look: Look) {
        // Nothing before and nothing now: no redraw.
        if (this.edges.all { it == null } && edges.all { it == null }) return
        this.edges = edges
        this.look = look
        invalidateSelf()
    }

    /** What is drawn now: the gradient's two colors and whether it runs across; null when nothing is. */
    internal fun drawn(): Triple<Int, Int, Boolean>? {
        if (parts().isEmpty()) return null
        val across = across()
        val (from, to) = ends(across) ?: return null
        return Triple(from, to, across)
    }

    /** The parts of the item to fill: beside each page, from its slot's outer edge to the next slot. */
    internal fun parts(): List<RectF> {
        val w = container.width.toFloat()
        val h = container.height.toFloat()
        val cells = cells()
        val out = ArrayList<RectF>()
        for ((i, cell) in cells.withIndex()) {
            if (cell.edges.any { it == null } || !fitted(cell.image, page)) continue
            val left = if (i == 0) 0f else cell.image.left.toFloat()
            val right = if (i == cells.lastIndex) w else cells[i + 1].image.left.toFloat()
            // Where the page leaves room, up to a pixel under it, as its edge may land between two; elsewhere up to
            // the slot's edge. In whole pixels: the parts meet without a seam.
            page.set(
                if (page.left - left > ROUNDING) floor(page.left) + 1f else left,
                if (page.top > ROUNDING) floor(page.top) + 1f else 0f,
                if (right - page.right > ROUNDING) ceil(page.right) - 1f else right,
                if (h - page.bottom > ROUNDING) ceil(page.bottom) - 1f else h
            )
            out += ZoomImageView.bandsAround(left, 0f, right, h, page)
        }
        return out
    }

    private class Cell(val image: ZoomImageView, val edges: List<Edges?>)

    /** The slots that show, in screen order; two pages shown as one are a single one, laid out by the first. */
    private fun cells(): List<Cell> =
        if (joined) listOf(Cell(images[0], edges))
        else images.indices.filter { images[it].visibility != View.GONE }.map { Cell(images[it], listOf(edges[it])) }

    private val page = RectF()

    /** Puts where [image]'s page shows at rest into [out], in the item's coordinates; false while it shows none. */
    private fun fitted(image: ZoomImageView, out: RectF): Boolean {
        if (!image.fittedRect(out)) return false
        out.offset(image.left.toFloat(), image.top.toFloat())
        return true
    }

    /** True when there is as much room beside the pages as above and below them, or more: the gradient runs across. */
    private fun across(): Boolean {
        val all = RectF()
        for (cell in cells()) if (fitted(cell.image, page)) all.union(page)
        return container.width - all.width() >= container.height - all.height()
    }

    /** The gradient's colors as shown, left to right or top to bottom; null without any. */
    private fun ends(across: Boolean): Pair<Int, Int>? {
        val known = edges.filterNotNull()
        if (known.isEmpty()) return null
        return if (across) shown(known.first().left) to shown(known.last().right)
        else shown(mean(known.map { it.top })) to shown(mean(known.map { it.bottom }))
    }

    /** OKLab color [lab] through the page's [look], as [ZoomImageView.look] draws it: below Android 13 its filter alone. */
    private fun shown(lab: FloatArray): Int {
        val color = Oklab.toSrgb(lab[0], lab[1], lab[2]).fold(0xFF) { c, v -> (c shl 8) or (v * 255f + 0.5f).toInt().coerceIn(0, 255) }
        return (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) look else look.filterAlone()).apply(color)
    }

    /** The gradient over the whole item, its ends' colors held past it; null without any color. */
    private fun gradient(): Paint? {
        val across = across()
        val (from, to) = ends(across) ?: return null
        val key = listOf(from, to, across, container.width, container.height)
        if (shaded != key) {
            shaded = key
            val x = if (across) container.width.toFloat() else 0f
            val y = if (across) 0f else container.height.toFloat()
            paint.shader = LinearGradient(0f, 0f, x, y, from, to, Shader.TileMode.CLAMP)
        }
        return paint
    }

    override fun draw(canvas: Canvas) {
        val parts = parts()
        if (parts.isEmpty()) return
        val paint = gradient() ?: return
        for (part in parts) canvas.drawRect(part, paint)
    }

    /** True once the colors of every page shown are known. */
    private fun complete(): Boolean = cells().all { cell -> cell.edges.none { it == null } }

    /** Fills [canvas]'s clip with the gradient going on past the item, whether or not the pages leave room in it ([PageStrips]). */
    internal fun drawBeyond(canvas: Canvas) {
        if (complete()) gradient()?.let(canvas::drawPaint)
    }

    /** The color [drawBeyond] has at ([x], [y]) of the item, past its edges too; null while it draws nothing. */
    internal fun colorAt(x: Float, y: Float): Int? {
        if (!complete()) return null
        val across = across()
        val (from, to) = ends(across) ?: return null
        return ColorUtils.blendARGB(from, to, (if (across) x / container.width else y / container.height).coerceIn(0f, 1f))
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(filter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** Room up to this many pixels beside a page is a rounding of its size, not room. */
        private const val ROUNDING = 0.5f

        /** The share of a page's side its edge strips are wide. */
        private const val STRIP = 0.04f

        /** Samples taken along and across an edge strip. */
        private const val ALONG = 64
        private const val DEEP = 6

        private fun mean(colors: List<FloatArray>) = FloatArray(3) { k -> colors.sumOf { it[k].toDouble() }.toFloat() / colors.size }

        /** The edges of [page], a bitmap whose pixels can be read; a see-through pixel counts over black. Blocking. */
        fun sample(page: Bitmap): Edges {
            val w = page.width
            val h = page.height
            val dx = (w * STRIP).toInt().coerceAtLeast(1)
            val dy = (h * STRIP).toInt().coerceAtLeast(1)
            return Edges(
                left = strip(page, 0, 0, dx, h), top = strip(page, 0, 0, w, dy),
                right = strip(page, w - dx, 0, w, h), bottom = strip(page, 0, h - dy, w, h)
            )
        }

        /** The mean of a grid of [page]'s pixels in ([l], [t], [r], [b]), in OKLab. */
        private fun strip(page: Bitmap, l: Int, t: Int, r: Int, b: Int): FloatArray {
            val upright = b - t > r - l
            val nx = minOf(r - l, if (upright) DEEP else ALONG)
            val ny = minOf(b - t, if (upright) ALONG else DEEP)
            val sum = DoubleArray(3)
            for (j in 0 until ny) for (i in 0 until nx) {
                val c = page.getPixel(l + (2 * i + 1) * (r - l) / (2 * nx), t + (2 * j + 1) * (b - t) / (2 * ny))
                val a = (c ushr 24) / 255f / 255f
                val lab = Oklab.fromSrgb((c shr 16 and 0xFF) * a, (c shr 8 and 0xFF) * a, (c and 0xFF) * a)
                for (k in 0 until 3) sum[k] += lab[k].toDouble()
            }
            return FloatArray(3) { (sum[it] / (nx * ny)).toFloat() }
        }
    }
}
