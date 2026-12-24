package minty.emanata.net

import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import org.robolectric.Robolectric
import java.io.File
import java.io.FileNotFoundException

/**
 * A document provider serving the local folder [dir] as another app would serve its
 * files: ids are `top:` plus the path below [dir] (as the system's own storage spells
 * them), each file a plain file descriptor. [deny] answers as an app that took the
 * access back; [loading] makes the next listings say they are still loading, until
 * [finishLoading] tells of the rest.
 */
class FolderDocsProvider : DocumentsProvider() {
    @Volatile
    var dir: File? = null

    @Volatile
    var deny = false

    /** The name a file is shown under: an app's names need not be ones a folder could hold. */
    @Volatile
    var shown: (File) -> String = { it.name }

    /** Listings still to say they are loading, with only their first [loadingShows] entries. */
    @Volatile
    var loading = 0

    @Volatile
    var loadingShows = 1

    /** Listings asked for so far. */
    @Volatile
    var listings = 0
        private set

    /** Whether listings tell file sizes. */
    @Volatile
    var sizes = true

    /** Files opened so far. */
    @Volatile
    var opens = 0
        private set

    /** The id the folder's tree is picked at; its tree URI is [treeUri]. */
    fun treeUri(below: String = ""): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, idOf(below))

    /** Tells whoever watches a folder that was loading that the rest arrived. */
    fun finishLoading(below: String = "") {
        loading = 0
        context!!.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(AUTHORITY, idOf(below)), null)
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID)).apply {
            newRow().add(Root.COLUMN_ROOT_ID, "top").add(Root.COLUMN_DOCUMENT_ID, idOf(""))
        }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        check()
        return MatrixCursor(projection ?: COLUMNS).apply { add(this, documentId, fileOf(documentId)) }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        check()
        listings++
        val folder = fileOf(parentDocumentId)
        if (!folder.isDirectory) throw FileNotFoundException("Not a folder: $parentDocumentId")
        val children = folder.listFiles().orEmpty().sortedBy { it.name }
        val stillLoading = loading > 0
        if (stillLoading) loading--
        val cursor = MatrixCursor(projection ?: COLUMNS)
        for (child in if (stillLoading) children.take(loadingShows) else children) {
            add(cursor, childId(parentDocumentId, child.name), child)
        }
        if (stillLoading) {
            cursor.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            cursor.setNotificationUri(context!!.contentResolver, DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId))
        }
        return cursor
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        check()
        val file = fileOf(documentId)
        if (!file.isFile) throw FileNotFoundException("No file: $documentId")
        opens++
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        documentId == parentDocumentId || documentId.startsWith(parentDocumentId.trimEnd('/') + "/") || parentDocumentId == idOf("")

    private fun check() {
        if (deny) throw SecurityException("Access taken back")
    }

    private fun add(cursor: MatrixCursor, id: String, file: File) {
        if (!file.exists()) throw FileNotFoundException("Missing: $id")
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id)
            .add(Document.COLUMN_DISPLAY_NAME, if (id == idOf("")) dir!!.name else shown(file))
            .add(Document.COLUMN_MIME_TYPE, if (file.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream")
            .add(Document.COLUMN_SIZE, if (file.isDirectory || !sizes) null else file.length())
            .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            .add(Document.COLUMN_FLAGS, 0)
    }

    private fun fileOf(id: String): File {
        require(id.startsWith(PREFIX)) { "Not ours: $id" }
        val below = id.removePrefix(PREFIX)
        return if (below.isEmpty()) dir!! else File(dir!!, below)
    }

    private fun childId(parent: String, name: String) = if (parent == idOf("")) idOf(name) else "$parent/$name"

    companion object {
        const val AUTHORITY = "test.folder.documents"
        private const val PREFIX = "top:"

        private val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
        )

        fun idOf(below: String) = PREFIX + below

        /** Registers a provider serving [dir], declared as a document provider must be. */
        fun serve(dir: File): FolderDocsProvider {
            val info = ProviderInfo().apply {
                authority = AUTHORITY
                exported = true
                grantUriPermissions = true
                readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
                writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            }
            return Robolectric.buildContentProvider(FolderDocsProvider::class.java).create(info).get().also { it.dir = dir }
        }
    }
}
