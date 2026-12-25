package minty.emanata.data

import android.content.Context
import minty.emanata.files.BookUris

/**
 * What the app keeps that cannot be made again, beyond what [Library] holds: each book's
 * [Likeness] and the links of books shared. Cleared and forgotten together with it.
 */
object LibraryData {
    /**
     * Clears the library data ([Library.clearLibraryData]: books' and folders', not reading
     * statistics), the books' likenesses, the links of books shared (but those open now), the kinds
     * found of favorites and the last folder browsed.
     * Blocking.
     */
    fun clear(context: Context, library: Library) {
        library.clearLibraryData()
        LikenessStore(context).clear()
        BookUris.forgetKeys(context)
        FavoriteKindCache(context).retain(emptyList())
        Prefs(context).lastPath = null
    }

    /** Forgets everything kept for books [ids] ([Library.forgetBooks]), their likenesses and what is cached for them. Blocking. */
    fun forget(context: Context, library: Library, ids: Set<BookId>) {
        library.forgetBooks(ids)
        LikenessStore(context).remove(ids)
        BookCaches.forget(context, ids)
    }
}
