package minty.emanata.files

import android.content.Context
import android.net.Uri
import android.util.Log
import minty.emanata.data.BookIndex
import minty.emanata.net.Remotes
import minty.emanata.util.Formats
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import kotlin.math.abs

/**
 * The `content://` URIs [BookProvider] serves books by: `content://<package>.books/<key>/<name>`,
 * key = a random one issued for the book's path, so the URI tells nothing of where the book
 * is and only a URI this app issued opens anything; the name last, for apps that take a
 * file's name from its URI. Keys are kept on disk ([SharedKeys]), those of the
 * [SharedKeys.MAX_ACTIONS] latest share actions, for [SharedKeys.LIFE_MS] after each was last
 * handed out, and those of files open now ([BookProvider.openKeys]), so a URI still opens after
 * the app was stopped, from any of its processes.
 */
object BookUris {
    fun authority(packageName: String): String = "$packageName.books"

    /** The URI of the book at [path], shared alone ([all]). Blocking (disk). */
    fun of(context: Context, path: String): Uri = all(context, listOf(path)).single()

    /**
     * The URIs of the books at [paths], shared in one action: each with the key it was
     * issued before, else a new one, all kept together. Blocking (disk).
     */
    fun all(context: Context, paths: List<String>): List<Uri> =
        keysIn(context).issue(paths, BookProvider.openKeys()).zip(paths) { key, path ->
            Uri.Builder()
                .scheme("content")
                .authority(authority(context.packageName))
                .appendPath(key)
                .appendPath(File(path).name)
                .build()
        }

    /** The key of a URI [of] issued; null for any other. */
    fun keyOf(context: Context, uri: Uri): String? =
        if (uri.authority == authority(context.packageName)) uri.pathSegments.firstOrNull() else null

    /** The path [uri] stands for; null for one this app did not issue ([of]), no longer keeps or that expired. Blocking (disk). */
    fun pathOf(context: Context, uri: Uri): String? {
        if (uri.authority != authority(context.packageName)) return null
        return uri.pathSegments.firstOrNull()?.let { keysIn(context).pathOf(it, BookProvider.openKeys()) }
    }

    internal fun keysIn(context: Context) = SharedKeys(File(context.filesDir, SharedKeys.FILE))

    /** Forgets every key issued, so their URIs open nothing, except those of files open now. Blocking (disk). */
    fun forgetKeys(context: Context) = keysIn(context).clear(BookProvider.openKeys())

    /** Forgets the keys of books on share [id], those of files open now too: the share is gone. Blocking (disk). */
    fun forgetShare(context: Context, id: String) = keysIn(context).removeUnder(Remotes.rootOf(id))

    /** Forgets the keys that expired, except those of files open now. Blocking (disk). */
    fun dropExpired(context: Context) = keysIn(context).dropExpired(BookProvider.openKeys())

    /** The MIME type a file named [name] is sent as: registered types where there are, else common ones. */
    fun mimeOf(name: String): String = MIME[Formats.ext(name)] ?: "application/octet-stream"

    private val MIME = mapOf(
        "cbz" to "application/vnd.comicbook+zip",
        "cbr" to "application/vnd.comicbook-rar",
        "cb7" to "application/x-cb7",
        "cbt" to "application/x-cbt",
        "zip" to "application/zip",
        "rar" to "application/vnd.rar",
        "7z" to "application/x-7z-compressed",
        "tar" to "application/x-tar",
        "pdf" to "application/pdf",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "gif" to "image/gif",
        "bmp" to "image/bmp",
        "webp" to "image/webp",
        "avif" to "image/avif",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "jxl" to "image/jxl",
        "tif" to "image/tiff",
        "tiff" to "image/tiff",
        "jp2" to "image/jp2",
        "j2k" to "image/j2c",
        "jpx" to "image/jpx"
    )
}

/**
 * The keys [BookUris] issued, each with its book's path, the share action it was last
 * issued in and when, in [file], latest last: those of the [MAX_ACTIONS] latest actions, all of an
 * action together however many books it shared, until each expires ([LIFE_MS] after it was last
 * issued), and those a call is told are open. One line per key,
 * `key<TAB>path<TAB>action<TAB>time` with the path base64url-encoded; any other line is none.
 * Written whole through a temporary file and a rename, so a reader in another process never
 * sees half of it. [clock] tells the time, in milliseconds since 1970.
 */
internal class SharedKeys(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {

    /** A key issued for [path] in [action], last at [time]. */
    private data class Entry(val key: String, val path: String, val action: String, val time: Long)

    /** True while [e] holds. A clock set back gives a key [LIFE_MS] more at most. */
    private fun holds(e: Entry, now: Long): Boolean = abs(now - e.time) < LIFE_MS

    /**
     * The keys for [paths], shared in one new action: each the one issued before unless that
     * expired, else a new one. Expired keys and those of older actions go, but never those in [open].
     */
    fun issue(paths: List<String>, open: Set<String> = emptySet()): List<String> = synchronized(LOCK) {
        val now = clock()
        val (entries, expired) = read().partition { holds(it, now) }
        val action = newKey(ACTION_BYTES)
        val issued = paths.distinct().map { path -> Entry(entries.firstOrNull { it.path == path }?.key ?: newKey(KEY_BYTES), path, action, now) }
        val renewed = issued.map { it.key }.toSet()
        val all = entries.filter { it.key !in renewed } + issued
        val kept = all.map { it.action }.distinct().takeLast(MAX_ACTIONS).toSet()
        write(expired.filter { it.key in open } + all.filter { it.action in kept || it.key in open })
        paths.map { path -> issued.first { it.path == path }.key }
    }

    /** The key for [path], shared alone ([issue]). */
    fun issue(path: String, open: Set<String> = emptySet()): String = issue(listOf(path), open).single()

    /** Forgets every key but those in [open]; those too where they cannot be written, as with no space left. */
    fun clear(open: Set<String> = emptySet()) = synchronized(LOCK) {
        try {
            write(read().filter { it.key in open })
        } catch (e: IOException) {
            Log.w("SharedKeys", "Not written", e)
            file.delete()
        }
        Unit
    }

    /** Forgets the keys of what is at [root], a file or folder, and below it, open or not. */
    fun removeUnder(root: String) = keep { !BookIndex.under(it.path, root) }

    /** Forgets the keys that expired, but those in [open]. */
    fun dropExpired(open: Set<String> = emptySet()) {
        val now = clock()
        keep { holds(it, now) || it.key in open }
    }

    /** Keeps the keys that [stay]; writes nothing when all do. */
    private fun keep(stay: (Entry) -> Boolean) = synchronized(LOCK) {
        val entries = read()
        val left = entries.filter(stay)
        if (left.size < entries.size) write(left)
    }

    /** The path issued [key]; null when none was, it is no longer kept, or it expired and is not in [open]. */
    fun pathOf(key: String, open: Set<String> = emptySet()): String? {
        if (!KEY.matches(key)) return null
        val entry = synchronized(LOCK) { read() }.lastOrNull { it.key == key } ?: return null
        return entry.path.takeIf { key in open || holds(entry, clock()) }
    }

    private fun read(): List<Entry> {
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        return text.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 4 || parts[0].isEmpty()) return@mapNotNull null
            val time = parts[3].toLongOrNull() ?: return@mapNotNull null
            val path = runCatching { String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8) }.getOrNull()
            path?.takeIf { it.isNotEmpty() && '\u0000' !in it }?.let { Entry(parts[0], it, parts[2], time) }
        }.toList()
    }

    private fun write(entries: List<Entry>) {
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        part.writeText(entries.joinToString("") { "${it.key}\t${ENCODER.encodeToString(it.path.toByteArray(Charsets.UTF_8))}\t${it.action}\t${it.time}\n" })
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun newKey(bytes: Int): String = ENCODER.encodeToString(ByteArray(bytes).also { RANDOM.nextBytes(it) })

    companion object {
        const val FILE = "shared-books"

        /** How many share actions keep their keys: the books shared lately, however many at a time. */
        const val MAX_ACTIONS = 20

        /** How long a key holds after it was last handed out: a week. */
        const val LIFE_MS = 7 * 24 * 60 * 60_000L
        private const val KEY_BYTES = 16
        private const val ACTION_BYTES = 6
        private val KEY = Regex("[A-Za-z0-9_-]{22}")
        private val ENCODER = Base64.getUrlEncoder().withoutPadding()
        private val RANDOM = SecureRandom()
        private val LOCK = Any()
    }
}
