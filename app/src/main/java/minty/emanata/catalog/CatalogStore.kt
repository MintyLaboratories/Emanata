package minty.emanata.catalog

import minty.emanata.util.CacheFiles
import minty.emanata.util.Hashes
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The books of a catalog's folders as last listed, one JSON file per folder under [dir], so a
 * book in History or Favorites is known, and opens, without its list being asked for again.
 * [secrets] (what of the catalog's address may be a key) are never written: a mark stands for
 * each. The folders used longest ago go once there are more than [maxFolders].
 */
class CatalogStore(private val dir: File, private val secrets: List<String> = emptyList(), private val maxFolders: Int = MAX_FOLDERS) {
    private val memory = object : LinkedHashMap<String, CatalogFolder>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CatalogFolder>?) = size > IN_MEMORY
    }

    /** Folder [key] as kept; null when it is not. */
    @Synchronized
    fun get(key: String): CatalogFolder? {
        memory[key]?.let { return it }
        val file = fileOf(key).takeIf { it.isFile } ?: return null
        val found = runCatching { read(JSONObject(file.readText())) }.getOrNull()?.takeIf { it.key == key } ?: return null
        CacheFiles.touch(file)
        memory[key] = found
        return found
    }

    /** Keeps [folder], its first [MAX_BOOKS] books, in place of what was kept of it: sizes found out before stay for books not changed since. */
    @Synchronized
    fun put(folder: CatalogFolder) {
        val sizes = get(folder.key)?.books.orEmpty().filter { it.size >= 0 }.associateBy { it.name }
        val books = folder.books.take(MAX_BOOKS).map { b ->
            val before = sizes[b.name]?.takeIf { b.size < 0 && it.original == b.original && it.about == b.about && it.modified == b.modified }
            if (before != null) b.copy(size = before.size) else b
        }
        val kept = folder.copy(books = books)
        if (kept == memory[folder.key]) return
        write(kept)
        trim()
    }

    /** Keeps [size] as that of book [name] of folder [key], as opening it told. */
    @Synchronized
    fun sized(key: String, name: String, size: Long) {
        val folder = get(key) ?: return
        if (folder.books.none { it.name == name && it.size != size }) return
        write(folder.copy(books = folder.books.map { if (it.name == name) it.copy(size = size) else it }))
    }

    private fun write(folder: CatalogFolder) {
        memory[folder.key] = folder
        dir.mkdirs()
        val file = fileOf(folder.key)
        val part = File(dir, file.name + ".part")
        runCatching {
            part.writeText(json(folder).toString())
            if (!part.renameTo(file)) {
                file.delete()
                part.renameTo(file)
            }
        }
        part.delete()
    }

    private fun trim() {
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.size <= maxFolders) return
        files.map { it to it.lastModified() }.sortedBy { it.second }.take(files.size - maxFolders).forEach { it.first.delete() }
    }

    private fun fileOf(key: String) = File(dir, Hashes.sha256Hex(key).take(NAME_CHARS) + ".json")

    /** [text] with a mark for each secret in it, and none of its own. */
    private fun veiled(text: String): String {
        var out = text.replace(MARK, "")
        secrets.forEachIndexed { i, secret -> out = out.replace(secret, "$MARK$i$MARK") }
        return out
    }

    private fun unveiled(text: String): String {
        var out = text
        secrets.forEachIndexed { i, secret -> out = out.replace("$MARK$i$MARK", secret) }
        return out
    }

    private fun json(folder: CatalogFolder) = JSONObject()
        .put("key", folder.key).put("title", veiled(folder.title)).put("follows", folder.follows.name)
        .put("books", JSONArray().also { out -> folder.books.forEach { out.put(json(it)) } })

    private fun json(b: CatalogBook) = JSONObject().put("name", b.name).put("title", veiled(b.title)).put("id", veiled(b.identity))
        .putOpt("original", b.original?.let(::veiled)).put("size", b.size).put("about", b.about).put("modified", b.modified)
        .putOpt("cover", b.cover?.let(::veiled)).putOpt("closed", b.closed?.name)
        .putOpt("pages", when (val p = b.pages) {
            is BookPages.Zip -> JSONObject().put("zip", veiled(p.url)).put("size", p.size).put("count", p.count)
            is BookPages.Each -> JSONObject().put("each", veiled(p.template)).put("ext", p.ext).put("count", p.count)
            null -> null
        })

    private fun read(o: JSONObject): CatalogFolder {
        val books = o.getJSONArray("books")
        return CatalogFolder(o.getString("key"), unveiled(o.getString("title")), List(books.length()) { book(books.getJSONObject(it)) }, Follows.valueOf(o.getString("follows")))
    }

    private fun book(o: JSONObject) = CatalogBook(
        o.getString("name"), unveiled(o.getString("title")), unveiled(o.getString("id")), o.text("original"),
        o.getLong("size"), o.getLong("about"), o.getLong("modified"),
        o.optJSONObject("pages")?.let { p ->
            p.text("zip")?.let { BookPages.Zip(it, p.getLong("size"), p.getInt("count")) } ?: BookPages.Each(p.text("each")!!, p.getString("ext"), p.getInt("count"))
        },
        o.text("cover"), o.text("closed")?.let { Closed.valueOf(it) }
    )

    private fun JSONObject.text(key: String): String? = if (has(key)) unveiled(getString(key)) else null

    companion object {
        const val DIR = "catalogs"
        const val MAX_FOLDERS = 2000

        /** The most books one folder keeps. */
        const val MAX_BOOKS = 10_000
        private const val IN_MEMORY = 32
        private const val NAME_CHARS = 32

        /** Around the number standing for a secret; taken out of any other text. */
        private const val MARK = "\u0001"

        /** Where share [id]'s store lies under the app's [filesDir]. */
        fun dirIn(filesDir: File, id: String) = File(File(filesDir, DIR), id)
    }
}
