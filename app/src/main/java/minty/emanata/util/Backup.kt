package minty.emanata.util

import android.content.Context
import minty.emanata.data.BookId
import minty.emanata.data.Library
import minty.emanata.data.Likeness
import minty.emanata.data.LikenessStore
import minty.emanata.data.Prefs
import minty.emanata.data.ReaderLayout
import minty.emanata.data.UpstreamBackup
import minty.emanata.net.AesGcmBox
import minty.emanata.net.ShareBackup
import minty.emanata.net.ShareStore
import minty.emanata.theme.BackgroundImages
import minty.emanata.theme.ThemeStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Exports favorites, history, bookmarks, read markers, per-series settings,
 * statistics, preferences, network shares ([ShareBackup]) and the likeness of each
 * book with data kept ([LikenessStore], so a re-encoded copy can still take its data
 * over) to a single JSON document, and restores them. Pictures added as theme backgrounds
 * ([BackgroundImages]) go along, up to [MAX_PICTURE_BYTES] of them.
 *
 * A backup is only ever read or written through a file the user picked, and a
 * restore accepts nothing but the known keys, with the expected JSON types.
 */
object Backup {
    private const val APP = "Emanata"

    /** Names a restorable backup may carry: this app's and its upstream's ([UpstreamBackup]). */
    private val APPS = setOf(APP, UpstreamBackup.APP)
    private const val VERSION = 1

    /** More nesting than any backup has: it could run out of stack halfway through a restore. */
    private const val MAX_DEPTH = 64

    /** The most pictures a backup carries, in bytes: eight of the largest. */
    private const val MAX_PICTURE_BYTES = 8 * BackgroundImages.MAX_BYTES

    /** The most a backup's likenesses take, in bytes: thousands of long books. */
    private const val MAX_LIKENESS_BYTES = 8 * 1024 * 1024

    /** Largest backup file that will be read: its pictures in Base64, its likenesses, and the rest, a few MB when thousands were read. */
    const val MAX_BYTES = 8L * 1024 * 1024 + MAX_LIKENESS_BYTES + MAX_PICTURE_BYTES / 3 * 4

    /**
     * The backup of [context]'s app; share passwords sealed with [password] when one is given,
     * else for [deviceId], unless not [withPasswords]. One saved here that cannot be opened now is
     * left out, and [unopened] is told. Blocking: sealing takes a moment.
     */
    fun export(
        context: Context, withPasswords: Boolean = true, deviceId: String? = ShareBackup.deviceId(context), password: CharArray? = null, unopened: () -> Unit = {}
    ): String {
        val root = JSONObject()
        root.put("app", APP)
        root.put("version", VERSION)
        root.put("time", System.currentTimeMillis())
        val library = Library(context)
        root.put("library", library.exportAll())
        val likeness = exportLikeness(LikenessStore(context).rows(library.kept().keys))
        if (likeness.length() > 0) root.put("likeness", likeness)
        val p = JSONObject()
        for ((k, v) in Prefs(context).exportAll()) p.put(k, v)
        root.put("prefs", p)
        val pictures = exportPictures(BackgroundImages(context), ThemeStore(context).pictures())
        if (pictures.length() > 0) root.put("backgrounds", pictures)
        val shares = ShareStore(context).all { if (withPasswords) unopened() }
        if (shares.isNotEmpty()) root.put("shares", ShareBackup.export(shares, deviceId, withPasswords, password))
        return root.toString(2)
    }

    /** A backup [read] and found restorable; nothing of it is stored before [restore]. */
    class Content internal constructor(internal val root: JSONObject, internal val library: JSONObject) {
        internal val shares: JSONObject? get() = root.optJSONObject("shares")

        /** True when share passwords in it are sealed with a typed password: [unlock] opens them, or it restores without them. */
        val needsPassword: Boolean get() = shares?.let(ShareBackup::needsPassword) == true

        /** What opens its share passwords with [password], which is wiped; null when that is wrong. Blocking: takes a moment. */
        fun unlock(password: CharArray): AesGcmBox? = try {
            shares?.let { ShareBackup.unlock(it, password) }
        } finally {
            password.fill('\u0000')
        }
    }

    /** The backup [json] holds; null when it is not one of this app or its upstream. */
    fun read(json: String): Content? {
        if (tooDeep(json)) return null
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (root.optString("app") !in APPS || root.optInt("version", 0) !in 1..VERSION) return null
        val library = root.optJSONObject("library") ?: return null
        // A number JSON does not have, as 1e999, is read as an infinite one, which could not be stored again.
        if (runCatching { library.toString(0) }.isFailure) return null
        return Content(root, library)
    }

    /** True when [json] nests past [MAX_DEPTH]. */
    private fun tooDeep(json: String): Boolean {
        var depth = 0
        var quoted = false
        var i = 0
        while (i < json.length) {
            when (json[i]) {
                '\\' -> if (quoted) i++
                '"' -> quoted = !quoted
                '[', '{' -> if (!quoted && ++depth > MAX_DEPTH) return true
                ']', '}' -> if (!quoted) depth--
            }
            i++
        }
        return false
    }

    /** [read]s and [restore]s [json], without share passwords sealed with a typed password; false when it is not a backup. */
    fun import(context: Context, json: String, deviceId: String? = ShareBackup.deviceId(context)): Boolean {
        restore(context, read(json) ?: return false, deviceId)
        return true
    }

    /**
     * Restores [content], share passwords opened by [unlocked] ([Content.unlock]) or for [deviceId];
     * shares are added to those there, replacing any with the same id but keeping its working
     * password for the same server ([ShareBackup.merged]). What takes long or may fail comes
     * before anything is stored. False when there was no room for the settings, the library's data or a share. Blocking: opening passwords takes a moment.
     */
    fun restore(context: Context, content: Content, deviceId: String? = ShareBackup.deviceId(context), unlocked: AesGcmBox? = null): Boolean {
        val root = content.root
        val lib = content.library
        val upstream = root.optString("app") == UpstreamBackup.APP
        val shares = content.shares?.let { ShareBackup.import(it, deviceId, unlocked) }.orEmpty()
        val pictures = root.optJSONArray("backgrounds")?.let(::readPictures).orEmpty()

        val prefs = Prefs(context)
        root.optJSONObject("prefs")?.let { p ->
            val values = HashMap<String, Any>()
            p.keys().forEach { k ->
                when (val v = p.get(k)) {
                    is Boolean, is Int, is String -> values[k] = v
                }
            }
            prefs.importAll(values)
            if (upstream) UpstreamBackup.restore(values, prefs)
        }
        // Upstream's folder layouts are judged against the defaults just restored.
        val library = Library(context)
        library.importAll(if (upstream) UpstreamBackup.library(lib, ReaderLayout.of(prefs)) else lib)
        // What is only in memory goes as the app ends.
        val stored = listOf(prefs.stored(), library.stored()).all { it }
        // A picture that cannot be kept is skipped, as is a share whose password cannot be sealed here; the rest still restore.
        val images = BackgroundImages(context)
        for (picture in pictures) runCatching { images.keepCopy(picture) }
        root.optJSONArray("likeness")?.let { importLikeness(LikenessStore(context), it) }
        val store = ShareStore(context)
        val here = store.all().associateBy { it.id }
        val failures = shares.mapNotNull { share -> runCatching { store.put(ShareBackup.merged(share, here[share.id])) }.exceptionOrNull() }
        return stored && failures.none { it is ShareStore.NotStored }
    }

    /** The pictures called [names], in Base64, as many as fit [MAX_PICTURE_BYTES]. */
    private fun exportPictures(images: BackgroundImages, names: Set<String>): JSONArray {
        val out = JSONArray()
        var total = 0
        for (name in names.sorted()) {
            val bytes = images.bytes(name) ?: continue
            if (total + bytes.size > MAX_PICTURE_BYTES) continue
            total += bytes.size
            out.put(Base64.getEncoder().encodeToString(bytes))
        }
        return out
    }

    /** The pictures in [rows], unreadable ones left out; a kept picture's name follows from its content, so the themes find it. */
    private fun readPictures(rows: JSONArray): List<ByteArray> =
        (0 until rows.length()).mapNotNull { i -> (rows.opt(i) as? String)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() } }

    /** [rows], those taken last first in line, as many as fit [MAX_LIKENESS_BYTES]. */
    private fun exportLikeness(rows: List<LikenessStore.Row>): JSONArray {
        val out = JSONArray()
        var total = 0
        val fit = rows.sortedByDescending { it.time }.takeWhile { r ->
            // Each page on a line of its own ([export]), indented and quoted, its quotes and backslashes escaped.
            total += ROW_BYTES + r.fileName.toByteArray().size * 2 + r.likeness.stems.sumOf { s -> s.toByteArray().size + s.count { it == '"' || it == '\\' || it == '/' } + LINE_BYTES }
            total <= MAX_LIKENESS_BYTES
        }
        for (r in fit.sortedBy { it.id.hex }) {
            out.put(
                JSONObject()
                    .put("id", r.id.hex)
                    .put("print", r.likeness.print)
                    .put("strong", r.likeness.strong)
                    .put("stems", JSONArray(r.likeness.stems))
                    .put("name", r.fileName)
                    .put("time", r.time)
            )
        }
        return out
    }

    /** What a likeness takes in a backup beside its texts, and a page stem beside itself, at most. */
    private const val ROW_BYTES = 300
    private const val LINE_BYTES = 16

    /** Stores each well-formed likeness in [rows]; others are skipped. */
    private fun importLikeness(store: LikenessStore, rows: JSONArray) {
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            val id = BookId.parse(o.optString("id")) ?: continue
            val print = o.opt("print") as? String ?: continue
            val strong = o.opt("strong") as? Boolean ?: continue
            val name = o.opt("name") as? String ?: continue
            val time = (o.opt("time") as? Number)?.toLong() ?: continue
            val arr = o.optJSONArray("stems") ?: continue
            val stems = (0 until arr.length()).map { arr.opt(it) as? String }
            if (print.isEmpty() || stems.any { it == null || !LikenessStore.storable(it) }) continue
            runCatching { store.put(id, Likeness(strong, print, stems.map { it!! }), name, time) }
        }
    }
}
