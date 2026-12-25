package minty.emanata.net

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException

/**
 * Folders other apps serve, added through the system's folder picker as shares of kind
 * [ShareKind.DOCUMENTS] ([DocTree]): the access the picker gave is kept across restarts,
 * and given up when the folder is removed.
 */
object DocTrees {
    /**
     * Adds the folder [tree] the system's folder picker gave, keeping read access to it:
     * a new share named as the serving app names the folder, or the one already reading
     * that folder (its access taken again, a refusal it remembered forgotten).
     * Blocking: asks the serving app for the name. Throws, giving the access up again, when it cannot be stored.
     */
    fun add(context: Context, tree: Uri): Share {
        val resolver = context.contentResolver
        resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val store = ShareStore(context)
        store.all().firstOrNull { (it.path as? DocTree)?.uri == tree.toString() }?.let { found ->
            Remotes.retry(found.id)
            return found
        }
        val share = Share(ShareStore.newId(), nameOf(resolver, tree), DocTree(tree.toString()), "", "")
        try {
            store.put(share)
        } catch (e: IOException) {
            release(context, share)
            throw e
        }
        return share
    }

    /** Gives up the access kept for [share]'s folder; nothing for another kind of share. */
    fun release(context: Context, share: Share) {
        val tree = (share.path as? DocTree)?.uri ?: return
        val resolver = context.contentResolver
        val held = resolver.persistedUriPermissions.firstOrNull { it.uri.toString() == tree } ?: return
        val flags = (if (held.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (held.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        runCatching { resolver.releasePersistableUriPermission(held.uri, flags) }
    }

    /**
     * The folder's name as the serving app gives it; else the last part of its id (the
     * system's own storage spells ids `volume:path`).
     */
    fun nameOf(resolver: ContentResolver, tree: Uri): String {
        val id = DocumentsContract.getTreeDocumentId(tree)
        val named = runCatching {
            resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, id), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
        return named?.takeIf { it.isNotBlank() } ?: id.substringAfterLast(':').substringAfterLast('/').ifEmpty { id }
    }
}
