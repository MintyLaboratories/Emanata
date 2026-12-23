package minty.emanata.catalog

import minty.emanata.data.BookId
import minty.emanata.util.CacheFiles
import minty.emanata.util.Hashes
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The books of a catalog's folders as last listed, one JSON file per folder under [dir], so a
 * book in History or Favorites is known, and opens, without its list being asked for again.
 * Books their list no longer names are kept beside them ([CatalogFolder.past]).
 * [secrets] (what of the catalog's address may be a key) are never written ([Veil]). The
 * folders used longest ago go once there are more than [maxFolders].
 */
class CatalogStore(private val dir: File, secrets: List<String> = emptyList(), private val maxFolders: Int = MAX_FOLDERS) {
    private val veil = Veil(secrets)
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

    /** Keeps [folder], its first [MAX_BOOKS] books and [MAX_PAST] past ones, in place of what was kept of it: sizes found out before stay for books not changed since, and Book IDs of their files for those of the same identity. */
    @Synchronized
    fun put(folder: CatalogFolder) {
        val known = get(folder.key)?.let { it.books + it.past }.orEmpty().associateBy { it.name }
        fun List<CatalogBook>.asKnown() = map { b ->
            val before = known[b.name] ?: return@map b
            val same = before.original == b.original && before.about == b.about && before.modified == b.modified
            b.copy(size = if (b.size < 0 && same) before.size else b.size, fileId = b.fileId ?: before.fileId?.takeIf { before.identity == b.identity })
        }
        val kept = folder.copy(
            books = folder.books.take(MAX_BOOKS).asKnown(), past = folder.past.take(MAX_PAST).asKnown(),
            forgot = folder.forgot || folder.books.size > MAX_BOOKS || folder.past.size > MAX_PAST
        )
        if (kept == memory[folder.key]) return
        write(kept)
        trim()
    }

    /** Keeps [size] as that of book [name] of folder [key], as opening it told. */
    fun sized(key: String, name: String, size: Long) = edit(key, name) { it.copy(size = size) }

    /** Keeps [id] as the Book ID of the file of book [name] of folder [key], as a copy of it told. */
    fun copied(key: String, name: String, id: BookId) = edit(key, name) { it.copy(fileId = id.hex) }

    @Synchronized
    private fun edit(key: String, name: String, change: (CatalogBook) -> CatalogBook) {
        val folder = get(key) ?: return
        fun List<CatalogBook>.changed() = map { if (it.name == name) change(it) else it }
        val changed = folder.copy(books = folder.books.changed(), past = folder.past.changed())
        if (changed != folder) write(changed)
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

    private fun veiled(text: String) = veil.over(text)

    private fun unveiled(text: String) = veil.off(text)

    private fun json(folder: CatalogFolder) = JSONObject()
        .put("key", folder.key).put("title", veiled(folder.title)).put("follows", folder.follows.name).put("whole", folder.whole).put("alone", folder.alone).putOpt("ref", folder.ref).putOpt("next", folder.next)
        .put("books", json(folder.books)).put("past", json(folder.past)).put("forgot", folder.forgot)

    private fun json(books: List<CatalogBook>) = JSONArray().also { out -> books.forEach { out.put(json(it)) } }

    private fun json(b: CatalogBook) = JSONObject().put("name", b.name).put("title", veiled(b.title)).put("id", veiled(b.identity))
        .putOpt("original", b.original?.let(::veiled)).put("size", b.size).put("about", b.about).put("modified", b.modified)
        .putOpt("cover", b.cover?.let(::veiled)).putOpt("closed", b.closed?.name).putOpt("fileId", b.fileId)
        .putOpt("pages", when (val p = b.pages) {
            is BookPages.Zip -> JSONObject().put("zip", veiled(p.url)).put("size", p.size).put("count", p.count)
            is BookPages.Each -> JSONObject().put("each", veiled(p.template)).put("ext", p.ext).put("count", p.count)
            is BookPages.Listed -> JSONObject().put("listed", JSONArray(p.addresses.map(::veiled))).put("ext", p.ext)
            is BookPages.Manifest -> JSONObject().put("manifest", veiled(p.url)).put("count", p.count)
            null -> null
        })

    private fun read(o: JSONObject): CatalogFolder {
        fun books(name: String) = o.getJSONArray(name).let { all -> List(all.length()) { book(all.getJSONObject(it)) } }
        // Refs hold no key: they are kept as they are.
        fun ref(name: String) = if (o.has(name)) o.getString(name) else null
        return CatalogFolder(
            o.getString("key"), unveiled(o.getString("title")), books("books"), Follows.valueOf(o.getString("follows")),
            o.getBoolean("whole"), o.getBoolean("alone"), ref("ref"), ref("next"), books("past"), o.getBoolean("forgot")
        )
    }

    private fun book(o: JSONObject) = CatalogBook(
        o.getString("name"), unveiled(o.getString("title")), unveiled(o.getString("id")), o.text("original"),
        o.getLong("size"), o.getLong("about"), o.getLong("modified"),
        o.optJSONObject("pages")?.let(::pages),
        o.text("cover"), o.text("closed")?.let { Closed.valueOf(it) }, o.text("fileId")
    )

    private fun pages(p: JSONObject): BookPages {
        p.text("zip")?.let { return BookPages.Zip(it, p.getLong("size"), p.getInt("count")) }
        p.text("each")?.let { return BookPages.Each(it, p.getString("ext"), p.getInt("count")) }
        p.text("manifest")?.let { return BookPages.Manifest(it, p.getInt("count")) }
        val listed = p.getJSONArray("listed")
        return BookPages.Listed(List(listed.length()) { unveiled(listed.getString(it)) }, p.getString("ext"))
    }

    private fun JSONObject.text(key: String): String? = if (has(key)) unveiled(getString(key)) else null

    companion object {
        const val DIR = "catalogs"
        const val MAX_FOLDERS = 2000

        /** The most books one folder keeps. */
        const val MAX_BOOKS = 10_000

        /** The most books no longer listed one folder keeps. */
        const val MAX_PAST = 1000
        private const val IN_MEMORY = 32
        private const val NAME_CHARS = 32

        /** Where share [id]'s store lies under the app's [filesDir]. */
        fun dirIn(filesDir: File, id: String) = File(File(filesDir, DIR), id)
    }
}
