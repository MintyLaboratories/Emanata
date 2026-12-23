package minty.emanata.meta

import minty.emanata.data.ReadingDirection

/**
 * What Emanata embeds about a book: its reading [direction], the page chosen as its library
 * thumbnail ([cover]) and its spread choices ([firstAlone] too), every page named by its entry
 * name in the book it describes.
 * Bookmarks, history, color adjustments, AI picks, personal tags and hidden pages are
 * personal or page-list choices and are never embedded, so there is no place for them here.
 */
data class BookMetadata(
    val direction: Direction? = null,
    /** The page the user set as the library thumbnail ("Set as thumbnail"); null when it is the first page. */
    val cover: String? = null,
    /** Pages the user shows alone ("Show alone"). */
    val alone: Set<String> = emptySet(),
    /** Pages the user pairs with the next page shown ("Pair with next"). */
    val pairedWithNext: Set<String> = emptySet(),
    /** The book's own "First page alone (this book)": true alone, false paired; null when it follows the reader's setting. */
    val firstAlone: Boolean? = null,
    /**
     * The page [firstAlone] was set for: the first one not hidden. A new file starting with another
     * page takes no [firstAlone]; null: not checked.
     */
    val firstShown: String? = null
) {
    /**
     * A reading direction and where it [from]; [vetted] when the user set or confirmed it.
     * Only a vetted direction goes into the standard `Manga` field.
     */
    data class Direction(val dir: ReadingDirection, val from: From, val vetted: Boolean = from != From.DETECTED)

    /** Where a direction comes from. */
    enum class From {
        /** Set for this book. */
        BOOK,

        /** Set for the book's folder. */
        FOLDER,

        /** Found by direction detection. */
        DETECTED
    }

    val isEmpty: Boolean get() = direction == null && cover == null && alone.isEmpty() && pairedWithNext.isEmpty() && firstAlone == null
}
