package minty.emanata.ui

import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.children

/** Whether [c] is part of a word that no line may split; Japanese, Chinese and Korean break anywhere. */
private fun inWord(c: Char) = c.isLetterOrDigit() && c < '\u2E80'

/** The first word of this text that two lines share, as "Kieru|nek"; null when every word is whole. */
internal fun TextView.brokenWord(): String? {
    val layout = layout ?: return null
    val text = layout.text
    val at = (0 until layout.lineCount - 1).map(layout::getLineEnd).firstOrNull { inWord(text[it - 1]) && inWord(text[it]) } ?: return null
    return text.substring(0, at).takeLastWhile(::inWord) + "|" + text.substring(at).takeWhile(::inWord)
}

/** The texts shown under this view with a word broken. */
internal fun View.brokenWords(): List<String> = when {
    visibility != View.VISIBLE -> emptyList()
    this is TextView -> listOfNotNull(brokenWord()?.let { "$it in \"$text\"" })
    this is ViewGroup -> children.flatMap { it.brokenWords() }.toList()
    else -> emptyList()
}

/** The texts shown under this view taller than their own view, or that a view above cuts off below. */
internal fun View.cutTexts(): List<String> = when {
    visibility != View.VISIBLE -> emptyList()
    this is TextView -> listOfNotNull("\"$text\" is cut".takeIf { layout != null && layout.height > height - compoundPaddingTop - compoundPaddingBottom + 1 })
    this is ViewGroup -> children.flatMap { child ->
        val below = this !is ScrollView && child.visibility == View.VISIBLE && child.bottom > height + 1
        child.cutTexts() + if (below) listOf("${child.javaClass.simpleName} ends at ${child.bottom} of $height") else emptyList()
    }.toList()
    else -> emptyList()
}
