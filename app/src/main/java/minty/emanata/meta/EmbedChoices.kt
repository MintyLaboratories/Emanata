package minty.emanata.meta

import minty.emanata.data.BookId
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.ReadingDirection

/** The user's choices for a book that are embedded in it ([BookMetadata]), from the library. */
object EmbedChoices {
    /**
     * Book [id]'s embedded choices: the direction the reader applies by the user's choice (the
     * book's own layout when it has one, else that of [folder], the folder whose layout the
     * reader applies; none when [folder] is null, as the reader then uses neither), its cover
     * and its spread choices, each page named by [pageNames] (the book's page entry names in
     * book order, hidden pages included). Choices on pages [pageNames] lacks drop.
     */
    fun of(library: Library, id: BookId, folder: String?, pageNames: List<String>): BookMetadata {
        fun name(page: Int) = pageNames.getOrNull(page)
        val direction = folder?.let { f ->
            val own = library.bookLayout(id)
            if (own != null) own.direction(BookMetadata.From.BOOK) else library.folderLayout(f)?.direction(BookMetadata.From.FOLDER)
        }
        val spreads = library.spreadOverrides(id)
        return BookMetadata(
            direction = direction,
            cover = library.coverPage(id)?.let(::name),
            alone = spreads.alone.mapNotNullTo(HashSet(), ::name),
            pairedWithNext = spreads.paired.mapNotNullTo(HashSet(), ::name)
        )
    }

    private fun FolderLayout.direction(from: BookMetadata.From): BookMetadata.Direction? =
        if (dirChosen) ReadingDirection.of(dir)?.let { BookMetadata.Direction(it, from) } else null
}
