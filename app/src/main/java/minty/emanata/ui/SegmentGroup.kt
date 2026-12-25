package minty.emanata.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.icu.text.BreakIterator
import android.text.Layout
import android.text.StaticLayout
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.children
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import minty.emanata.util.Locales

/**
 * Segmented buttons of one width, side by side while every text shows whole on one line or two;
 * where one does not, as in a long language on a phone, one under another. Buttons given an icon
 * show it in place of their text where the texts of all do not fit on one line; the text then
 * stays for screen readers and as a tooltip.
 */
class SegmentGroup @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : MaterialButtonToggleGroup(context, attrs) {

    /** The buttons' space above and below them as styled, taken away while they are stacked. */
    private var inset = -1

    /** The buttons given an icon, as they show by name. */
    private val named = LinkedHashMap<MaterialButton, Named>()

    /** What a button given an icon shows: its [name], with its padding between icon and text as styled, or the [icon]. */
    private class Named(val name: CharSequence, val icon: Drawable, val gap: Int)

    override fun onFinishInflate() {
        super.onFinishInflate()
        for (button in children.filterIsInstance<MaterialButton>()) {
            named[button] = Named(button.text, button.icon ?: continue, button.iconPadding)
            button.icon = null
        }
    }

    /** Shows the buttons given an icon by it, or by name. */
    private fun showIcons(icons: Boolean) {
        for ((button, its) in named) {
            if (icons == (button.icon != null)) continue
            button.text = if (icons) "" else its.name
            button.icon = if (icons) its.icon else null
            button.iconPadding = if (icons) 0 else its.gap
            button.iconSize = (button.textSize * ICON_SIZE).toInt()
            button.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            button.contentDescription = if (icons) its.name else null
            button.tooltipText = if (icons) its.name else null
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) arrange(MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun arrange(room: Int) {
        val shown = children.filterIsInstance<MaterialButton>().filter { it.visibility != View.GONE }.toList()
        if (shown.isEmpty()) return
        val share = room / shown.size
        var lines = shown.maxOf { linesIn(it, named[it]?.name ?: it.text, share) }
        val icons = lines > 1 && shown.any { it in named }
        if (icons) lines = shown.maxOf { if (it in named) 1 else linesIn(it, it.text, share) }
        // Where the other texts are too long even so, all stand one under another, with room for their names.
        showIcons(icons && lines <= MOST_LINES)
        val stacked = lines > MOST_LINES
        if (inset < 0) inset = shown[0].insetTop
        val to = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != to) orientation = to
        for (button in shown) {
            val most = if (stacked) Int.MAX_VALUE else lines
            if (button.maxLines != most) button.maxLines = most
            val space = if (stacked) 0 else inset
            if (button.insetTop != space) {
                button.insetTop = space
                button.insetBottom = space
            }
            // Read by this very pass, so no new one is asked for.
            (button.layoutParams as LinearLayout.LayoutParams).apply {
                width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
                // Side by side all are as tall as the tallest: a line and an icon differ, and so do scripts.
                height = if (stacked) LinearLayout.LayoutParams.WRAP_CONTENT else LinearLayout.LayoutParams.MATCH_PARENT
                weight = if (stacked) 0f else 1f
            }
        }
    }

    /** The lines [text] takes on [button], [share] wide, without breaking inside a word; more than [MOST_LINES] where one would. */
    private fun linesIn(button: MaterialButton, text: CharSequence, share: Int): Int {
        val width = share - button.paddingLeft - button.paddingRight
        if (Layout.getDesiredWidth(text, button.paint) <= width) return 1
        if (width <= 0) return MOST_LINES + 1
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, button.paint, width).build()
        val breaks = BreakIterator.getLineInstance(Locales.of(resources)).apply { setText(text.toString()) }
        val whole = (0 until layout.lineCount - 1).all { breaks.isBoundary(layout.getLineEnd(it)) }
        return if (whole) layout.lineCount else MOST_LINES + 1
    }

    private companion object {
        const val MOST_LINES = 2

        /** An icon's size, in text sizes: it grows with the text. */
        const val ICON_SIZE = 1.4f
    }
}
