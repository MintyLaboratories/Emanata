package minty.emanata.ui

import android.icu.text.BreakIterator
import android.text.Layout
import android.widget.TextView
import minty.emanata.util.Locales
import kotlin.math.ceil

/** The room texts need for lines that end between words only. */
internal object WholeWords {

    /** The width of the widest piece of [text], written as [view]'s, that no line may break. */
    fun widest(view: TextView, text: CharSequence = view.text): Int {
        val breaks = BreakIterator.getLineInstance(Locales.of(view.resources)).apply { setText(text.toString()) }
        // A text view keeps both sides of a hyphen on one line.
        val ends = generateSequence { breaks.next().takeIf { it != BreakIterator.DONE } }
            .filterNot { it < text.length && text[it - 1] == '-' && text[it].isLetterOrDigit() }.toList()
        val pieces = (listOf(0) + ends).zip(ends) { from, to -> text.subSequence(from, to).trimEnd() }
        return ceil(pieces.maxOfOrNull { Layout.getDesiredWidth(it, view.paint) } ?: 0f).toInt()
    }
}
