package minty.emanata.data

import android.content.Context
import minty.emanata.files.BookUris
import minty.emanata.files.FileWork
import minty.emanata.net.DocTrees
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore

/** Removes a share, folder of another app or catalog from the app, and what the app kept of it. */
object ShareRemoval {
    /**
     * Removes share [id] with its Location, listings and the links of its books shared to other
     * apps. False, changing nothing, while a file operation works on it ([FileWork.usesShare]).
     * [forgetLists], when asked for, and [clearCaches] are to follow.
     * Throws, changing nothing, when that cannot be stored. Blocking: closing the share's connection may wait on the network.
     */
    fun remove(context: Context, id: String): Boolean {
        if (FileWork.usesShare(id)) return false
        val app = context.applicationContext
        val root = Remotes.rootOf(id)
        val store = ShareStore(app)
        val share = store.get(id)
        store.remove(id)
        BookUris.forgetShare(app, id)
        share?.let { DocTrees.release(app, it) }
        Prefs(app).setLocationStart(root, null)
        LocationSpace(app).remove(root)
        return true
    }

    /** Forgets the favorites, history and bookmarks of share [id], just [remove]d, those still on their way ([AskedWrites]) too. */
    suspend fun forgetLists(context: Context, id: String) {
        val root = Remotes.rootOf(id)
        AskedWrites.make(AskedWrites.Kind.FAVORITES.at(listOf(root))) { Library(context.applicationContext).removeListsUnder(root) }
    }

    /** Clears what is cached of share [id], just [remove]d ([BookCaches.shareRemoved]). Blocking: may take a while. */
    fun clearCaches(context: Context, id: String) = BookCaches.shareRemoved(context, Library(context), id)
}
