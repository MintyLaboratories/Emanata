package minty.emanata.ui

import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.children

/** Whether [c] is part of a word that no line may split; Japanese, Chinese and Korean break anywhere. */
private fun inWord(c: Char) = c.isLetterOrDigit() && c < '\u2E80'

/** The words of this text that two lines share, as "Kieru|nek". */
private fun TextView.splitWords(): Sequence<String> {
    val layout = layout ?: return emptySequence()
    val text = layout.text
    return (0 until layout.lineCount - 1).asSequence().map(layout::getLineEnd).filter { inWord(text[it - 1]) && inWord(text[it]) }
        .map { text.substring(0, it).takeLastWhile(::inWord) + "|" + text.substring(it).takeWhile(::inWord) }
}

/** The first word of this text that two lines share, as "Kieru|nek"; null when every word is whole. */
internal fun TextView.brokenWord(): String? = splitWords().firstOrNull()

/** The texts shown under this view with a word broken: each such word, in its line of text. */
internal fun View.brokenWords(): List<String> = when {
    visibility != View.VISIBLE -> emptyList()
    this is TextView -> splitWords().map { word -> "$word in \"${text.lines().firstOrNull { word.replace("|", "") in it } ?: text}\"" }.toList()
    this is ViewGroup -> children.flatMap { it.brokenWords() }.toList()
    else -> emptyList()
}

/** The texts shown under this view taller than their own view, or that a view above cuts off below. */
internal fun View.cutTexts(): List<String> = when {
    visibility != View.VISIBLE -> emptyList()
    this is TextView -> (height - compoundPaddingTop - compoundPaddingBottom).let { room -> listOfNotNull("\"$text\" is cut: ${layout?.height} of $room".takeIf { layout != null && layout.height > room + 1 }) }
    this is ViewGroup -> children.flatMap { child ->
        val below = this !is ScrollView && child.visibility == View.VISIBLE && child.bottom > height + 1
        child.cutTexts() + if (below) listOf("${child.javaClass.simpleName} ends at ${child.bottom} of $height") else emptyList()
    }.toList()
    else -> emptyList()
}
