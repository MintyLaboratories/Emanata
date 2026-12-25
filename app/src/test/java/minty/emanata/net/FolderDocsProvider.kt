package minty.emanata.net

import android.content.pm.ProviderInfo
import android.database.ContentObserver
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
import java.util.concurrent.ConcurrentHashMap

/**
 * A document provider serving the local folder [dir] as another app would serve its
 * files: ids are `top:` plus the path below [dir] (as the system's own storage spells
 * them), each file a plain file descriptor. [deny] answers as an app that took the
 * access back; [loading] makes the next listings say they are still loading, until
 * [finishLoading] tells of the rest. As the system's own storage does, it answers for an id
 * whose file is gone as for a wrong one.
 */
class FolderDocsProvider : DocumentsProvider() {
    @Volatile
    var dir: File? = null

    @Volatile
    var deny = false

    /** The name a file is shown under: an app's names need not be ones a folder could hold, nor told at all (null). */
    @Volatile
    var shown: (File) -> String? = { it.name }

    /** Names of files and folders listed without their id. */
    val withoutId: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Listings watched for more so far. */
    @Volatile
    var watched = 0
        private set

    /** Listings still to say they are loading, with only their first [loadingShows] entries. */
    @Volatile
    var loading = 0

    @Volatile
    var loadingShows = 1

    /** What listings say went wrong, with only their first [errorShows] entries; null for nothing. */
    @Volatile
    var error: String? = null

    @Volatile
    var errorShows = 0

    /** Names of files and folders listed, but not given: how each fails. */
    val refused = ConcurrentHashMap<String, () -> Exception>()

    /** The size told for a file. */
    @Volatile
    var sizeOf: (File) -> Long = { it.length() }

    /** The files by ids that stay theirs when they are renamed ([rename]), as a cloud drive's do; null for ids by path. */
    private var lasting: ConcurrentHashMap<String, File>? = null

    /** Gives each file an id that stays its own. */
    fun lastingIds() {
        lasting = ConcurrentHashMap(mapOf(idOf("") to dir!!))
    }

    /** Renames [from] to [to], both below [dir], their ids staying with [lastingIds]. */
    fun rename(from: String, to: String) {
        val old = File(dir!!, from)
        val new = File(dir!!, to)
        check(old.renameTo(new))
        lasting?.let { all -> for ((id, file) in all) if (file.startsWith(old)) all[id] = if (file == old) new else File(new, file.relativeTo(old).path) }
    }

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
        refused[folder.name]?.let { throw it() }
        val children = folder.listFiles().orEmpty().sortedBy { it.name }
        val stillLoading = loading > 0
        if (stillLoading) loading--
        val cursor = object : MatrixCursor(projection ?: COLUMNS) {
            override fun registerContentObserver(observer: ContentObserver?) {
                super.registerContentObserver(observer)
                watched++
            }
        }
        val told = error
        for (child in if (stillLoading) children.take(loadingShows) else if (told != null) children.take(errorShows) else children) {
            add(cursor, childId(parentDocumentId, child.name), child, told = child.name !in withoutId)
        }
        if (stillLoading) {
            cursor.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            cursor.setNotificationUri(context!!.contentResolver, DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId))
        }
        if (told != null) cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, told) }
        return cursor
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        check()
        val file = fileOf(documentId)
        if (!file.isFile) throw FileNotFoundException("No file: $documentId")
        refused[file.name]?.let { throw it() }
        opens++
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        if (!fileOf(documentId).exists()) throw IllegalArgumentException("Failed to determine if $documentId is child of $parentDocumentId")
        return fileOf(documentId).startsWith(fileOf(parentDocumentId))
    }

    private fun check() {
        if (deny) throw SecurityException("Access taken back")
    }

    private fun add(cursor: MatrixCursor, id: String, file: File, told: Boolean = true) {
        if (!file.exists()) throw FileNotFoundException("Missing: $id")
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, if (told) id else null)
            .add(Document.COLUMN_DISPLAY_NAME, if (id == idOf("")) dir!!.name else shown(file))
            .add(Document.COLUMN_MIME_TYPE, if (file.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream")
            .add(Document.COLUMN_SIZE, if (file.isDirectory || !sizes) null else sizeOf(file))
            .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            .add(Document.COLUMN_FLAGS, 0)
    }

    private fun fileOf(id: String): File {
        lasting?.let { return requireNotNull(it[id]) { "Not known: $id" } }
        require(id.startsWith(PREFIX)) { "Not ours: $id" }
        val below = id.removePrefix(PREFIX)
        return if (below.isEmpty()) dir!! else File(dir!!, below)
    }

    private fun childId(parent: String, name: String): String {
        val all = lasting ?: return if (parent == idOf("")) idOf(name) else "$parent/$name"
        val file = File(fileOf(parent), name)
        return all.entries.firstOrNull { it.value == file }?.key ?: "id${all.size}".also { all[it] = file }
    }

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
