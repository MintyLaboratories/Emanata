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
     * What the book's file [said] already fills in what the library has nothing for, as opening
     * the book would ([EmbeddedSeed.apply]), unless it was read in before ([Library.embedSeeded]).
     */
    fun best(
        library: Library, id: BookId?, folder: String?, pageNames: List<String>, detected: DirectionDetection.Detected?, said: EmbeddedSeed? = null
    ): BookMetadata {
        val choices = if (id != null) of(library, id, folder, pageNames) else BookMetadata()
        val unread = said?.takeUnless { id != null && library.embedSeeded(id) }
        val filled = if (unread == null) choices else choices.filledFrom(unread, pageNames, if (id == null) emptySet() else library.hiddenIn(id, online = false)).let {
            // A confirmed direction becomes the book's own, over its folder's.
            if (folder != null && unread.confirmed != null && id?.let(library::bookLayout) == null) it.copy(direction = unread.confirmed) else it
        }
        if (filled.direction != null) return filled
        val found = detected ?: unread?.direction?.let(::detectedIn) ?: return filled
        return filled.copy(direction = BookMetadata.Direction(found.direction, BookMetadata.From.DETECTED, found.source == DirectionDetection.Source.EMBEDDED))
    }

    /** Direction [embedded] in a file as detection finds it there. */
    fun detectedIn(embedded: BookMetadata.Direction) =
        DirectionDetection.Detected(embedded.dir, if (embedded.vetted) DirectionDetection.Source.EMBEDDED else DirectionDetection.Source.EMBEDDED_UNVETTED)

    /**
     * What "Embed metadata" embeds for the folder of loose images at [folder] as it is packed:
     * its own direction, which becomes the book's, else that of [parent], the folder whose
     * layout the reader applies (null when it applies none). What its ComicInfo.xml [said]
     * already of its images, named [pageNames], goes in too, a confirmed direction over the parent's.
     */
    fun ofFolder(library: Library, folder: String, parent: String?, pageNames: List<String> = emptyList(), said: EmbeddedSeed? = null): BookMetadata {
        val direction = library.folderLayout(folder)?.direction(BookMetadata.From.BOOK) ?: said?.confirmed
            ?: parent?.let { library.folderLayout(it)?.direction(BookMetadata.From.FOLDER) } ?: said?.direction?.copy(from = BookMetadata.From.DETECTED)
        return BookMetadata(direction).let { if (said == null) it else it.filledFrom(said, pageNames, emptySet()) }
    }

    /** The direction these data confirm, as the book's own. */
    private val EmbeddedSeed.confirmed: BookMetadata.Direction? get() = direction?.takeIf { it.vetted }?.copy(from = BookMetadata.From.BOOK)

    /** These choices, those on pages missing here from [said], as [EmbeddedSeed.apply] fills them, of a book whose pages are [pageNames], those at [hidden] hidden. */
    private fun BookMetadata.filledFrom(said: EmbeddedSeed, pageNames: List<String>, hidden: Set<Int>): BookMetadata {
        fun name(page: Int) = pageNames.getOrNull(page)
        val spreads = if (alone.isEmpty() && pairedWithNext.isEmpty()) said.choices(pageNames.size) else null
        val first = firstAlone == null && said.firstAlone != null
        return copy(
            cover = cover ?: said.cover?.takeIf { it > 0 }?.let(::name),
            alone = spreads?.alone?.mapNotNullTo(HashSet(), ::name) ?: alone,
            pairedWithNext = spreads?.paired?.mapNotNullTo(HashSet(), ::name) ?: pairedWithNext,
            firstAlone = if (first) said.firstAlone else firstAlone,
            firstShown = if (first) HiddenPages.shown(pageNames.size, hidden).firstOrNull()?.let(::name) else firstShown
        )
    }

    /** The direction chosen, not the one continuous reads in: that is of this reader, not of the book. */
    private fun FolderLayout.direction(from: BookMetadata.From): BookMetadata.Direction? =
        if (dirChosen) ReadingDirection.of(pagedDir ?: dir)?.let { BookMetadata.Direction(it, from) } else null
}
