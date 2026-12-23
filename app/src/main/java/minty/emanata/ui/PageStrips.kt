package minty.emanata.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.graphics.ColorUtils
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.color.MaterialColors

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

    /** True when the strip above [root], or below it for [bottom], is light in its middle: its icons are to be dark. */
    fun light(bottom: Boolean): Boolean = MaterialColors.isColorLight(ColorUtils.compositeColors(dim, middle(bottom)))

    private fun middle(bottom: Boolean): Int {
        val x = root.width / 2
        val (item, holder) = items().firstOrNull { (v, _) -> x >= v.left && x < v.right && v.top < root.height && v.bottom > 0 } ?: return color
        val point = floatArrayOf((x - item.left).toFloat(), if (bottom) root.height.toFloat() else 0f)
        val back = Matrix()
        if (!placeOf(holder).invert(back)) return color
        back.mapPoints(point)
        return holder.surround?.colorAt(point[0], point[1]) ?: color
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(filter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
