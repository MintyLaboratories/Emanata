package minty.emanata.meta

import minty.emanata.data.BookId
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.ReadingDirection
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.HiddenPages

/** The user's choices for a book that are embedded in it ([BookMetadata]), from the library. */
object EmbedChoices {
    /**
     * Book [id]'s embedded choices: the direction the reader applies by the user's choice (the
     * book's own layout when it has one, else that of [folder], the folder whose layout the
     * reader applies; none when [folder] is null, as the reader then uses neither), its cover
     * and its spread choices (its own "First page alone" too, with the first page not hidden,
     * which it applies to), each page named by [pageNames] (the book's page entry names in book
     * order, hidden pages included). Choices on pages [pageNames] lacks drop.
     */
    fun of(library: Library, id: BookId, folder: String?, pageNames: List<String>): BookMetadata {
        fun name(page: Int) = pageNames.getOrNull(page)
        val direction = folder?.let { f ->
            val own = library.bookLayout(id)
            if (own != null) own.direction(BookMetadata.From.BOOK) else library.folderLayout(f)?.direction(BookMetadata.From.FOLDER)
        }
        val spreads = library.spreadsIn(id, online = false)
        val firstAlone = library.firstPageAlone(id)
        return BookMetadata(
            direction = direction,
            cover = library.coverIn(id, online = false)?.let(::name),
            alone = spreads.alone.mapNotNullTo(HashSet(), ::name),
            pairedWithNext = spreads.paired.mapNotNullTo(HashSet(), ::name),
            firstAlone = firstAlone,
            firstShown = if (firstAlone == null) null else HiddenPages.shown(pageNames.size, library.hiddenIn(id, online = false)).firstOrNull()?.let(::name)
        )
    }

    /**
     * What "Embed metadata" embeds for book [id] unreviewed: [of]'s choices, and when they hold
     * no direction, the one [detected] (unvetted, unless it was read from vetted embedded data).
     */
    fun best(library: Library, id: BookId?, folder: String?, pageNames: List<String>, detected: DirectionDetection.Detected?): BookMetadata {
        val choices = if (id != null) of(library, id, folder, pageNames) else BookMetadata()
        if (choices.direction != null || detected == null) return choices
        val vetted = detected.source == DirectionDetection.Source.EMBEDDED
        return choices.copy(direction = BookMetadata.Direction(detected.direction, BookMetadata.From.DETECTED, vetted))
    }

    /**
     * What "Embed metadata" embeds for the folder of loose images at [folder] as it is packed:
     * its own direction, which becomes the book's, else that of [parent], the folder whose
     * layout the reader applies (null when it applies none).
     */
    fun ofFolder(library: Library, folder: String, parent: String?): BookMetadata {
        val direction = library.folderLayout(folder)?.direction(BookMetadata.From.BOOK)
            ?: parent?.let { library.folderLayout(it)?.direction(BookMetadata.From.FOLDER) }
        return BookMetadata(direction)
    }

    private fun FolderLayout.direction(from: BookMetadata.From): BookMetadata.Direction? =
        if (dirChosen) ReadingDirection.of(dir)?.let { BookMetadata.Direction(it, from) } else null
}
