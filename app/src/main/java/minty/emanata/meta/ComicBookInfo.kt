package minty.emanata.meta

import java.math.BigDecimal
import java.util.Locale

/**
 * ComicBookInfo: the JSON some tools keep in a ZIP archive's comment
 * (`{"appID": …, "ComicBookInfo/1.0": {…}}`). Emanata only reads it, to convert it into
 * ComicInfo.xml fields and take it out of the comment, which then holds human text only.
 */
object ComicBookInfo {
    /** ComicBookInfo found in a comment: its data as ComicInfo [fields], and the comment's bytes [without] it. */
    class Found(val fields: List<Pair<String, String>>, val without: ByteArray)

    /** ComicInfo's credit fields, in schema order, and the ComicBookInfo roles each takes (as ComicTagger maps them; UK spellings read as US ones, [role]). */
    private val CREDITS = listOf(
        "Writer" to setOf("writer", "plotter", "scripter", "author"),
        "Penciller" to setOf("artist", "penciller", "penciler", "breakdowns", "pencils"),
        "Inker" to setOf("inker", "artist", "finishes", "inks"),
        "Colorist" to setOf("colorist", "colorer", "colors"),
        "Letterer" to setOf("letterer", "letters"),
        "CoverArtist" to setOf("cover", "covers", "coverartist", "cover artist"),
        "Editor" to setOf("editor"),
        "Translator" to setOf("translator")
    )

    private const val KEY_PREFIX = "ComicBookInfo/"

    /** Deepest nesting read; real data nests three levels. */
    private const val MAX_DEPTH = 32

    /** Lines starting with `{` tried at most, so a crafted comment cannot make the search slow. */
    private const val MAX_TRIES = 16

    /**
     * The ComicBookInfo in archive [comment] (UTF-8, as its format says): a JSON object
     * holding a `ComicBookInfo/…` key, starting a line (one of the first [MAX_TRIES] that start
     * with `{`) and with nothing after it on its last line. [Found.without] leaves out that object with its lines and one line break next to
     * them. Null when there is none, or the comment is not UTF-8.
     */
    fun find(comment: ByteArray): Found? {
        if (comment.isEmpty()) return null
        val text = String(comment, Charsets.UTF_8)
        if (!text.toByteArray(Charsets.UTF_8).contentEquals(comment)) return null
        fun isBreak(c: Char) = c == '\n' || c == '\r'
        var next = 0
        var tries = 0
        while (next < text.length && tries < MAX_TRIES) {
            val lineStart = next
            next = (lineStart until text.length).firstOrNull { isBreak(text[it]) }?.plus(1) ?: text.length
            var brace = lineStart
            while (brace < next && text[brace].isWhitespace() && !isBreak(text[brace])) brace++
            if (brace >= text.length || text[brace] != '{') continue
            tries++
            val parser = Json(text, brace)
            val value = runCatching { parser.value(0) }.getOrNull() as? Map<*, *> ?: continue
            val body = value.entries.firstOrNull { (it.key as String).startsWith(KEY_PREFIX) }?.value as? Map<*, *> ?: continue
            val lineEnd = (parser.pos until text.length).firstOrNull { text[it] == '\n' || text[it] == '\r' } ?: text.length
            if (text.substring(parser.pos, lineEnd).isNotBlank()) continue
            var start = lineStart
            var end = lineEnd
            if (end < text.length) {
                end += if (text.startsWith("\r\n", end)) 2 else 1
            } else if (start > 0) {
                // Last in the comment: the line break before it goes instead.
                start -= if (start >= 2 && text.startsWith("\r\n", start - 2)) 2 else 1
            }
            return Found(fields(body), (text.substring(0, start) + text.substring(end)).toByteArray(Charsets.UTF_8))
        }
        return null
    }

    /**
     * ComicInfo fields of ComicBookInfo [body], under their schema names: title, series,
     * issue, counts, date, credits by role, publisher, genre, tags, language (as an ISO code),
     * rating (0-5) and comments as `Summary`. What ComicInfo has no field for (country,
     * number of volumes, vendor keys) is left out, as are values of the wrong kind.
     */
    internal fun fields(body: Map<*, *>): List<Pair<String, String>> {
        fun text(key: String): String? = when (val v = body[key]) {
            is String -> v.trim()
            is Json.Number -> v.raw
            else -> null
        }?.takeIf { it.isNotEmpty() }
        fun whole(key: String, range: LongRange): String? =
            text(key)?.toBigDecimalOrNull()?.takeIf { it.stripTrailingZeros().scale() <= 0 }?.toLong()?.takeIf { it in range }?.toString()
        val out = ArrayList<Pair<String, String>>()
        fun add(name: String, value: String?) {
            if (value != null) out += name to value
        }
        add("Title", text("title"))
        add("Series", text("series"))
        add("Number", text("issue"))
        add("Count", whole("numberOfIssues", 0..Long.MAX_VALUE))
        add("Volume", whole("volume", 0..Long.MAX_VALUE))
        add("Summary", text("comments"))
        add("Year", whole("publicationYear", 1..9999L))
        add("Month", whole("publicationMonth", 1..12L))
        val credits = (body["credits"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
        for ((field, roles) in CREDITS) {
            val people = credits.filter { (it["role"] as? String)?.let(::role) in roles }
                .mapNotNull { (it["person"] as? String)?.trim()?.takeIf(String::isNotEmpty) }.distinct()
            if (people.isNotEmpty()) add(field, people.joinToString(", "))
        }
        add("Publisher", text("publisher"))
        add("Genre", text("genre"))
        val tags = (body["tags"] as? List<*>).orEmpty().mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        if (tags.isNotEmpty()) add("Tags", tags.joinToString(", "))
        add("LanguageISO", text("language")?.let(::iso))
        add("CommunityRating", text("rating")?.toBigDecimalOrNull()?.takeIf { it >= BigDecimal.ZERO && it <= BigDecimal(5) }?.stripTrailingZeros()?.toPlainString())
        return out
    }

    /** Credit role [name] as [CREDITS] lists it: trimmed, lowercase, US spelling. */
    private fun role(name: String) = name.trim().lowercase(Locale.ROOT).replace("colou", "colo")

    /** The ISO 639-1 code of [language], given as a code or an English name ("English", "ja"); null when it is neither. */
    private fun iso(language: String): String? {
        val codes = Locale.getISOLanguages()
        val lower = language.lowercase(Locale.ROOT)
        if (lower in codes) return lower
        return codes.firstOrNull { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH).equals(language, ignoreCase = true) }
    }

    /** A small JSON reader from [pos] of [s]: objects as maps (first of a repeated key kept), arrays as lists, numbers as [Number]. */
    private class Json(private val s: String, var pos: Int) {
        /** A JSON number as written. */
        class Number(val raw: String)

        fun value(depth: Int): Any? {
            require(depth <= MAX_DEPTH) { "Too deep" }
            space()
            return when (s[pos]) {
                '{' -> obj(depth)
                '[' -> array(depth)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun obj(depth: Int): Map<String, Any?> {
            pos++
            val out = LinkedHashMap<String, Any?>()
            space()
            if (s[pos] == '}') return out.also { pos++ }
            while (true) {
                space()
                val key = string()
                space()
                expect(':')
                val v = value(depth + 1)
                if (key !in out) out[key] = v
                space()
                if (s[pos] == ',') pos++ else return out.also { expect('}') }
            }
        }

        private fun array(depth: Int): List<Any?> {
            pos++
            val out = ArrayList<Any?>()
            space()
            if (s[pos] == ']') return out.also { pos++ }
            while (true) {
                out += value(depth + 1)
                space()
                if (s[pos] == ',') pos++ else return out.also { expect(']') }
            }
        }

        private fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                val c = s[pos++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> out.append(s.substring(pos, pos + 4).toInt(16).toChar()).also { pos += 4 }
                            else -> throw IllegalArgumentException("Bad escape")
                        }
                    }
                    c < ' ' -> throw IllegalArgumentException("Control character")
                    else -> out.append(c)
                }
            }
        }

        private fun number(): Number {
            val m = NUMBER.matchAt(s, pos) ?: throw IllegalArgumentException("Not a value")
            pos = m.range.last + 1
            return Number(m.value)
        }

        private fun literal(word: String, value: Any?): Any? {
            require(s.startsWith(word, pos)) { "Not a value" }
            pos += word.length
            return value
        }

        private fun expect(c: Char) {
            require(s[pos] == c) { "Expected $c" }
            pos++
        }

        private fun space() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) pos++
        }

        companion object {
            private val NUMBER = Regex("""-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?""")
        }
    }
}
