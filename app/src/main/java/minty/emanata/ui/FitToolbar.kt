package minty.emanata.ui

import android.content.Context
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.widget.ActionMenuView
import androidx.core.view.children
import androidx.core.view.isVisible
import com.google.android.material.appbar.MaterialToolbar

/**
 * A toolbar that shows its title whole in a [Compact] window while it can: a little smaller, or
 * on two lines when it has no subtitle ([TitleFit]). Elsewhere a plain one-line toolbar.
 */
class FitToolbar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : MaterialToolbar(context, attrs) {

    /** The title's and subtitle's sizes as styled, in pixels; read from the first ones measured. */
    private var titleSize = 0f
    private var subtitleSize = 0f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (Compact.of(resources) && fitTitle()) super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /** Sets the title's size and lines for the space measured; true when that changed. */
    private fun fitTitle(): Boolean {
        // Out of the toolbar while the search field is open.
        val view = label(title) ?: return false
        if (titleSize == 0f) titleSize = view.textSize
        val sub = label(subtitle)
        if (sub != null && subtitleSize == 0f) subtitleSize = sub.textSize
        val paint = TextPaint(view.paint).apply { textSize = titleSize }
        val width = titleWidth()
        if (width <= 0) return false
        val text = title.toString()
        val lineHeight = paint.fontMetrics.run { bottom - top }
        // Both shrink alike, so together they count as one tall line.
        val subHeight = sub?.let { TextPaint(it.paint).apply { textSize = subtitleSize }.fontMetrics.run { bottom - top } } ?: 0f
        val fit = TitleFit.pick(paint.measureText(text), lineHeight + subHeight, width, measuredHeight - paddingTop - paddingBottom - titleMarginTop - titleMarginBottom, Compact.textScale(resources), two = sub == null) { scale ->
            wraps(text, TextPaint(paint).apply { textSize = titleSize * scale }, width)
        }
        val changed = size(view, titleSize * fit.scale) or (sub != null && size(sub, subtitleSize * fit.scale))
        if (view.maxLines == fit.lines) return changed
        view.isSingleLine = fit.lines == 1
        view.maxLines = fit.lines
        view.ellipsize = TextUtils.TruncateAt.END
        return true
    }

    /** True when [text] in [paint] shows whole on two lines [width] wide, no word cut in two. */
    private fun wraps(text: String, paint: TextPaint, width: Int): Boolean =
        text.split(' ').all { paint.measureText(it) <= width } &&
            StaticLayout.Builder.obtain(text, 0, text.length, paint, width).setIncludePad(false).build().lineCount <= 2

    /** The width the bar leaves a title, as it lays its title out: between the start button and the menu. */
    private fun titleWidth(): Int {
        val start = children.filterIsInstance<ImageButton>().filter { it.isVisible }.sumOf { it.measuredWidth }
        val end = children.filterIsInstance<ActionMenuView>().filter { it.isVisible }.sumOf { it.measuredWidth }
        return measuredWidth - paddingLeft - paddingRight - titleMarginStart - titleMarginEnd -
            maxOf(currentContentInsetStart, start) - maxOf(currentContentInsetEnd, end)
    }

    /** The shown view of the bar's own [text], its title or subtitle. */
    private fun label(text: CharSequence?): TextView? =
        if (text.isNullOrEmpty()) null else children.filterIsInstance<TextView>().firstOrNull { it.visibility != View.GONE && it.text === text || it.text.toString() == text.toString() }

    private fun size(view: TextView, px: Float): Boolean {
        if (kotlin.math.abs(view.textSize - px) < 0.5f) return false
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        return true
    }
}
