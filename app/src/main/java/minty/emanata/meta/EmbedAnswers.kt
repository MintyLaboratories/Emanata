package minty.emanata.meta

import minty.emanata.data.ReadingDirection

/** What the Embed dialog makes of a book's best values and the user's answers: confirmed values, so vetted. */
object EmbedAnswers {
    /**
     * The answers given for one book: [direction] as picked (null: none embedded), [changed]
     * when it is not the one offered; whether its chosen [cover] and its [spreads] choices go in.
     */
    data class Answer(val direction: ReadingDirection?, val changed: Boolean, val cover: Boolean = true, val spreads: Boolean = true)

    /**
     * [best] as confirmed with [answer]. A direction picked over the one offered is the
     * user's for this book; one left as offered keeps where it came from. Either is vetted.
     * Given for the rest of the books ("Use these answers for the rest"), a picked direction
     * applies to each, while one left as offered stays each book's own.
     */
    fun confirmed(best: BookMetadata, answer: Answer): BookMetadata {
        val direction = if (answer.changed) {
            answer.direction?.let { BookMetadata.Direction(it, BookMetadata.From.BOOK, vetted = true) }
        } else {
            best.direction?.copy(vetted = true)
        }
        return BookMetadata(
            direction,
            cover = best.cover.takeIf { answer.cover },
            alone = if (answer.spreads) best.alone else emptySet(),
            pairedWithNext = if (answer.spreads) best.pairedWithNext else emptySet()
        )
    }
}
