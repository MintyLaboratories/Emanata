package minty.emanata.ui

import android.icu.text.BreakIterator
import android.text.Layout
import android.util.TypedValue
import android.view.View.MeasureSpec
import android.widget.TextView
import androidx.core.util.TypedValueCompat
import minty.emanata.util.Locales
import kotlin.math.ceil

/** The room texts need for lines that end between words only. */
internal object WholeWords {

    /** The width of the widest piece of [text], written as [view]'s, that no line may break. */
    fun widest(view: TextView, text: CharSequence = view.text): Int = pieces(view, text).maxOfOrNull { width(view, it) } ?: 0

    /** The pieces of [text], in [view]'s language, that no line may break. */
    fun pieces(view: TextView, text: CharSequence = view.text): List<CharSequence> {
        val breaks = BreakIterator.getLineInstance(Locales.of(view.resources)).apply { setText(text.toString()) }
        // A text view keeps both sides of a hyphen on one line.
        val ends = generateSequence { breaks.next().takeIf { it != BreakIterator.DONE } }
            .filterNot { it < text.length && text[it - 1] == '-' && text[it].isLetterOrDigit() }.toList()
        return (listOf(0) + ends).zip(ends) { from, to -> text.subSequence(from, to).trimEnd() }
    }

    /** How wide [piece] is, written as [view]'s text. */
    fun width(view: TextView, piece: CharSequence): Int = ceil(Layout.getDesiredWidth(piece, view.paint)).toInt()
}

/**
 * Fits the letters of [view] to its width as it is measured: where the system's larger text makes
 * a word wider than a line, they shrink to the size at which it fits, at most to their normal one.
 * A word too wide even then, as a file name may be, breaks and shrinks nothing.
 */
internal class WholeWordsSize(private val view: TextView) {

    /** The size as styled, and the one last shrunk to; pixels. */
    private var full = 0f
    private var shrunk = 0f

    fun fit(widthMeasureSpec: Int) {
        if (view.textSize != shrunk) full = view.textSize else size(full)
        shrunk = 0f
        val room = MeasureSpec.getSize(widthMeasureSpec) - view.compoundPaddingLeft - view.compoundPaddingRight
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED || room <= 0) return
        val metrics = view.resources.displayMetrics
        val normal = TypedValueCompat.pxToSp(full, metrics) * metrics.density
        val fitting = room * (full / normal).coerceAtLeast(1f)
        val words = WholeWords.pieces(view).filter { WholeWords.width(view, it) <= fitting }
        // A little less than in proportion, and more than once if need be: glyphs' widths are rounded.
        repeat(3) {
            val widest = words.maxOfOrNull { WholeWords.width(view, it) } ?: 0
            if (widest <= room) return
            size(view.textSize * room / widest * 0.98f)
            shrunk = view.textSize
        }
    }

    private fun size(px: Float) = view.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
}
