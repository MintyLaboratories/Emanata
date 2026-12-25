package minty.emanata.ui

import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.net.Remotes
import minty.emanata.util.Formats
import java.io.File

/**
 * Books whose own reading direction was changed in the reader since the library last showed. The
 * library then offers once to update the files still saying another one ([due]): a book open in the
 * reader cannot be written.
 */
internal object DirectionOffers {
    private val changed = LinkedHashMap<BookId, String>()

    /** Notes that [book]'s own direction was just chosen. */
    fun changed(book: BookRef) = synchronized(changed) { changed[book.id] = book.path }

    /** The books changed and not taken yet. */
    fun pending(): List<BookRef> = synchronized(changed) { changed.map { (id, path) -> BookRef(id, path) } }

    /** The [pending] books, forgotten here: their offer is made. */
    fun take(): List<BookRef> = synchronized(changed) { pending().also { changed.clear() } }

    /**
     * The confirmed direction embedded in [book]'s file when it differs from the book's own one and
     * "Embed metadata" can write the file: a CBZ or ZIP on the device, writable and still that book.
     * Null when there is nothing to offer. Blocking.
     */
    fun due(book: BookRef, library: Library, prefs: Prefs): ReadingDirection? {
        if (!prefs.perSeries || Remotes.isRemote(book.path) || Formats.ext(File(book.path).name) !in Formats.ZIP) return null
        val own = library.bookLayout(book.id)?.takeIf { it.dirChosen } ?: return null
        val embedded = library.embeddedDirection(book.id)?.takeIf { it.key != (own.pagedDir ?: own.dir) } ?: return null
        val file = File(book.path)
        return embedded.takeIf { file.canWrite() && BookIds.known(file) == book.id }
    }
}
