package minty.emanata.data

import minty.emanata.reader.HiddenPages
import org.json.JSONArray
import org.json.JSONObject

/**
 * The two ways to count the pages of a book whose file leaves out some of those it is read from
 * online: [online] pages there and [file] in the file, without those at [out] (by place online;
 * null while it is not known which).
 */
class PageCounts(val online: Int, val file: Int, val out: Set<Int>?) {
    /**
     * The file's page for page [page] online: the next one it has for one left out, its last for the
     * last. Not known which are left out, the first page it may be, so nothing unread is passed over.
     */
    fun toFile(page: Int): Int = when {
        page >= online - 1 -> file - 1
        out != null -> HiddenPages.toShown(page, out)
        else -> page - (online - file)
    }.coerceIn(0, file - 1)

    /** The page online for page [page] of the file; not known which are left out, the first it may be. */
    fun toOnline(page: Int): Int = (if (out == null) page else HiddenPages.toBook(page, out)).coerceIn(0, online - 1)

    /** Where each page goes, by place, from one count to that of the file ([toFile]) or online: -1 for one left out there. */
    fun moves(toFile: Boolean): IntArray =
        if (toFile) IntArray(online) { if (out != null && it in out) -1 else toFile(it) } else IntArray(file) { toOnline(it) }

    /** Puts these into [o], in place of those it has. */
    fun writeTo(o: JSONObject): JSONObject = o.put(ONLINE, online).put(FILE, file).put(OUT, out?.let { JSONArray(it.sorted()) })

    companion object {
        private const val ONLINE = "online"
        private const val FILE = "file"
        private const val OUT = "out"

        /** What [writeTo] wrote; null for anything that does not add up. */
        fun of(o: JSONObject): PageCounts? {
            val online = o.optInt(ONLINE)
            val file = o.optInt(FILE)
            val out = o.optJSONArray(OUT)?.let { a -> (0 until a.length()).mapTo(HashSet()) { a.optInt(it, -1) } }
            return PageCounts(online, file, out).takeIf { file in 1 until online && (out == null || out.size == online - file && out.all { it in 0 until online }) }
        }
    }
}
