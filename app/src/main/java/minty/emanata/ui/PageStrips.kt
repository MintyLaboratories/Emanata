package minty.emanata.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * The reader window's background with "Page colors" ([minty.emanata.data.Surround.PAGE]): around
 * [root], in the strips of the system bars it leaves free, the gradients around the pages of
 * [pager] go on ([PageSurround.drawBeyond]), each beside its own page, so they move with the
 * pages; [color] where a page has none yet. It follows them when told to draw again.
 */
class PageStrips(private val color: Int, private val root: View, private val pager: ViewPager2) : Drawable() {
    /** Laid over the strips, as the night filter is over the pages; transparent for none. */
    var dim = Color.TRANSPARENT
        set(value) {
            field = value
            invalidateSelf()
        }

    private val at = IntArray(2)
    private val turned = Matrix()

    /** The items laid out in [pager] with a surround, by their view. */
    private fun items(): Sequence<Pair<View, PageAdapter.PageHolder>> {
        val list = pager.getChildAt(0) as RecyclerView
        return list.children.mapNotNull { v -> (list.getChildViewHolder(v) as? PageAdapter.PageHolder)?.takeIf { it.surround != null }?.let { v to it } }
    }

    /** From the coordinates of [holder]'s container, as it is turned, to those of its item. */
    private fun placeOf(holder: PageAdapter.PageHolder): Matrix = turned.apply {
        set(holder.container.matrix)
        postTranslate(holder.container.left.toFloat(), holder.container.top.toFloat())
    }

    override fun draw(canvas: Canvas) {
        canvas.drawColor(color)
        root.getLocationInWindow(at)
        val (x, y) = at
        if (x <= bounds.left && y <= bounds.top && x + root.width >= bounds.right && y + root.height >= bounds.bottom) return
        val all = canvas.save()
        canvas.clipOutRect(x, y, x + root.width, y + root.height)
        for ((item, holder) in items()) {
            val one = canvas.save()
            // An item at an edge of the screen has the strip past it too.
            canvas.clipRect(
                if (item.left <= 0) bounds.left else x + item.left,
                if (item.top <= 0) bounds.top else y + item.top,
                if (item.right >= root.width) bounds.right else x + item.right,
                if (item.bottom >= root.height) bounds.bottom else y + item.bottom
            )
            canvas.translate((x + item.left).toFloat(), (y + item.top).toFloat())
            canvas.concat(placeOf(holder))
            holder.surround?.drawBeyond(canvas)
            canvas.restoreToCount(one)
        }
        canvas.restoreToCount(all)
        canvas.drawColor(dim)
    }

    /** True when dark icons read best on the status bar's strip, above [root]. */
    fun statusLight(): Boolean = light(ALONG.map { colorAt(it * root.width, 0f) })

    /** True when dark icons read best on the navigation bar's strip: at the side [bar], its insets, has it, else below [root]. */
    fun navigationLight(bar: Insets): Boolean {
        val w = root.width.toFloat()
        val h = root.height.toFloat()
        val side = if (bar.bottom > 0) null else if (bar.right > 0) w else if (bar.left > 0) 0f else null
        return light(ALONG.map { if (side == null) colorAt(it * w, h) else colorAt(side, it * h) })
    }

    private fun light(colors: List<Int>): Boolean = darkIconsOn(colors.map { ColorUtils.compositeColors(dim, it) })

    /** The strips' color, not dimmed, beside or at ([x], [y]) of [root]. */
    private fun colorAt(x: Float, y: Float): Int {
        val inX = x.toInt().coerceAtMost(root.width - 1)
        val inY = y.toInt().coerceAtMost(root.height - 1)
        val (item, holder) = items().firstOrNull { (v, _) -> inX in v.left until v.right && inY in v.top until v.bottom } ?: return color
        val point = floatArrayOf(x - item.left, y - item.top)
        val back = Matrix()
        if (!placeOf(holder).invert(back)) return color
        back.mapPoints(point)
        return holder.surround?.colorAt(point[0], point[1]) ?: color
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(filter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE

    companion object {
        /** Where along a strip its colors are taken, in shares of its length: icons lie at both ends and in the middle. */
        private val ALONG = floatArrayOf(0f, 0.5f, 1f)

        /** The luminance on which black and white have the same contrast. */
        private val EVEN = sqrt(1.05 * 0.05) - 0.05

        /** True when black icons over [colors] have a higher contrast than white ones, in the geometric mean. */
        fun darkIconsOn(colors: List<Int>): Boolean = colors.sumOf { ln((ColorUtils.calculateLuminance(it) + 0.05) / (EVEN + 0.05)) } > 0
    }
}
