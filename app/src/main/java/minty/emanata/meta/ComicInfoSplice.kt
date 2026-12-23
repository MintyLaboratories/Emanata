package minty.emanata.meta

import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ComicInfo
import minty.emanata.util.Sax
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Edits an existing ComicInfo.xml by splicing: only the root's children Emanata owns are
 * replaced (`PageCount`, `<Pages>`, and with [Embed] `Manga` and the `em:Emanata` element);
 * every other byte (other tools' elements, comments, white space, declarations) is copied.
 * A missing standard element goes in at its schema-order place, the Emanata element last.
 * Standard elements are found and written under the root's own prefix, if it has one.
 * The output is UTF-8: a UTF-8 source keeps its bytes, any other is transcoded whole and
 * its declaration says `utf-8`.
 */
object ComicInfoSplice {
    /** A ComicInfo.xml with nothing in it, spliced to make a new one. */
    val EMPTY: ByteArray get() = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n</ComicInfo>\n".toByteArray(Charsets.UTF_8)

    /**
     * What "Embed metadata" adds: the `Manga` rule of [metadata], and the Emanata element of
     * [emanata], indented as the file is; null keeps any Emanata element as it is.
     */
    class Embed(val metadata: BookMetadata, val emanata: EmanataData? = null)

    /**
     * [xml] for a book whose pages are [pages]: `PageCount` and `<Pages>` (rebuilt by
     * [ComicInfoWriter.pages], the source's page attributes carried) made right, [fields]
     * (converted from elsewhere) put in where the file has no value for them, and what
     * [embed] adds. Null when [xml] cannot be read as a ComicInfo document (not decodable,
     * not well formed, or another root): it is then kept as it is.
     */
    fun splice(xml: ByteArray, pages: List<OutputPage>, fields: List<Pair<String, String>> = emptyList(), embed: Embed? = null): ByteArray? {
        val charset = ComicInfo.charsetOf(xml)
        val decoded = try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(xml)).toString()
        } catch (e: CharacterCodingException) {
            return null
        }
        val bom = decoded.startsWith('\uFEFF')
        val text = decoded.removePrefix("\uFEFF")
        if (!wellFormed(text)) return null
        val root = Scanner(text).scan() ?: return null
        if (!localName(root.qName).equals("ComicInfo", ignoreCase = true)) return null
        val info = ComicInfo.parse(text)
        val edited = Splicer(text, root, info).apply {
            set("PageCount", pages.size.toString())
            setPages(ComicInfoWriter.pages(pages, info.pages))
            if (embed != null) {
                val manga = ComicInfoWriter.manga(info.manga, embed.metadata.direction)
                if (manga != info.manga) set("Manga", manga.xml)
                embed.emanata?.let(::setEmanata)
            }
            val seen = HashSet<String>()
            for ((name, value) in fields) {
                if (ComicInfoWriter.OWNED.any { it.equals(name, true) } || !seen.add(name.lowercase()) || value.isBlank()) continue
                if (info.fields.none { it.first.equals(name, true) }) fill(name, value)
            }
        }.result()
        val out = declaredUtf8(edited, charset != Charsets.UTF_8)
        // A UTF-8 source keeps its byte order mark; another's has no meaning in UTF-8.
        val body = out.toByteArray(Charsets.UTF_8)
        return if (bom && charset == Charsets.UTF_8) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + body else body
    }

    /** True when [text] is well-formed XML (names not checked against namespaces), read without fetching anything. */
    private fun wellFormed(text: String): Boolean = try {
        Sax.parse(InputSource(StringReader(text)), DefaultHandler(), namespaces = false)
        true
    } catch (e: Exception) {
        false
    }

    /** Where an element's name starts, in XML whose values are escaped. */
    private val TAG = Regex("</?")

    private val ENCODING = Regex("""(\sencoding\s*=\s*)(["'])([^"']*)\2""")

    /** [text] whose XML declaration, if any, names UTF-8: rewritten when [transcoded] or naming another encoding. */
    private fun declaredUtf8(text: String, transcoded: Boolean): String {
        if (!text.startsWith("<?xml")) return text
        val end = text.indexOf("?>")
        if (end < 0) return text
        val declaration = text.substring(0, end)
        val m = ENCODING.find(declaration) ?: return text
        if (!transcoded && m.groupValues[3].equals("utf-8", ignoreCase = true)) return text
        return text.substring(0, m.range.first) + m.groupValues[1] + m.groupValues[2] + "utf-8" + m.groupValues[2] + text.substring(m.range.last + 1)
    }

    private fun localName(qName: String) = qName.substringAfter(':')

    /** An element by its char offsets: [start] at `<`, [tagEnd] after its start tag, [closeStart] at its end tag (= [tagEnd] when empty), [end] after it. */
    private class Element(
        val qName: String,
        val start: Int,
        val tagEnd: Int,
        val selfClosing: Boolean,
        val attributes: List<Pair<String, String>>
    ) {
        var closeStart = tagEnd
        var end = tagEnd

        /** Where its first child element starts; -1 when it has none. */
        var firstChild = -1
        val children = ArrayList<Element>()

        fun attribute(name: String) = attributes.firstOrNull { it.first == name }?.second
    }

    /**
     * Finds the root and its child elements in well-formed XML [s], skipping comments,
     * CDATA, processing instructions and the document type; null when it does not hold together.
     */
    private class Scanner(private val s: String) {
        private var i = 0

        fun scan(): Element? {
            var root: Element? = null
            val open = ArrayList<Element>()
            while (true) {
                val lt = s.indexOf('<', i)
                if (lt < 0) break
                i = when {
                    s.startsWith("<!--", lt) -> after(s.indexOf("-->", lt + 4), 3)
                    s.startsWith("<![CDATA[", lt) -> after(s.indexOf("]]>", lt + 9), 3)
                    s.startsWith("<?", lt) -> after(s.indexOf("?>", lt + 2), 2)
                    s.startsWith("<!", lt) -> doctypeEnd(lt)
                    s.startsWith("</", lt) -> {
                        val gt = s.indexOf('>', lt)
                        if (gt < 0) return null
                        val e = open.removeLastOrNull() ?: return null
                        if (e.qName != s.substring(lt + 2, gt).trim()) return null
                        e.closeStart = lt
                        e.end = gt + 1
                        gt + 1
                    }
                    else -> {
                        val e = startTag(lt) ?: return null
                        when (open.size) {
                            0 -> if (root == null) root = e else return null
                            1 -> open[0].children += e
                            2 -> if (open[1].firstChild < 0) open[1].firstChild = lt
                        }
                        if (open.size == 1 && open[0].firstChild < 0) open[0].firstChild = lt
                        if (!e.selfClosing) open += e
                        e.tagEnd
                    }
                }
                if (i < 0) return null
            }
            return root?.takeIf { open.isEmpty() }
        }

        private fun after(at: Int, length: Int) = if (at < 0) -1 else at + length

        /** The end of a document type declaration at [lt], past its internal subset and quoted parts. */
        private fun doctypeEnd(lt: Int): Int {
            var depth = 0
            var j = lt + 2
            while (j < s.length) {
                when (val c = s[j]) {
                    '"', '\'' -> j = s.indexOf(c, j + 1).takeIf { it >= 0 } ?: return -1
                    '[' -> depth++
                    ']' -> depth--
                    '>' -> if (depth <= 0) return j + 1
                }
                j++
            }
            return -1
        }

        private fun startTag(lt: Int): Element? {
            var j = lt + 1
            while (j < s.length && !s[j].isWhitespace() && s[j] != '/' && s[j] != '>') j++
            val name = s.substring(lt + 1, j)
            if (name.isEmpty()) return null
            val attributes = ArrayList<Pair<String, String>>()
            while (true) {
                while (j < s.length && s[j].isWhitespace()) j++
                if (j >= s.length) return null
                if (s[j] == '>') return Element(name, lt, j + 1, false, attributes)
                if (s.startsWith("/>", j)) return Element(name, lt, j + 2, true, attributes).also { it.end = j + 2 }
                val nameStart = j
                while (j < s.length && !s[j].isWhitespace() && s[j] != '=' && s[j] != '/' && s[j] != '>') j++
                val attribute = s.substring(nameStart, j)
                while (j < s.length && s[j].isWhitespace()) j++
                if (j >= s.length || s[j] != '=') return null
                j++
                while (j < s.length && s[j].isWhitespace()) j++
                if (j >= s.length || (s[j] != '"' && s[j] != '\'')) return null
                val close = s.indexOf(s[j], j + 1)
                if (close < 0) return null
                attributes += attribute to s.substring(j + 1, close)
                j = close + 1
            }
        }
    }

    /** Collects the edits of [s] (root [root], read as [info]) and applies them. */
    private class Splicer(private val s: String, private val root: Element, private val info: ComicInfo) {
        private class Edit(val start: Int, val end: Int, val text: String)

        private val edits = ArrayList<Edit>()
        private val removed = HashSet<Element>()

        /** Elements to add, by schema rank ([ComicInfoWriter.ORDER.size] and over: after the schema's, ours last). */
        private val added = ArrayList<Pair<Int, String>>()

        /** The root's prefix with its colon; "" without one. */
        private val prefix = ComicInfo.prefixOf(root.qName)

        private val newline: String
        private val indent: String
        private val step: String

        init {
            val first = root.children.firstOrNull()
            val docBreak = if (s.contains("\r\n")) "\r\n" else "\n"
            val rootIndent = lineIndent(root.start) ?: ""
            if (first == null) {
                newline = docBreak
                indent = "$rootIndent  "
                step = "  "
            } else {
                val br = breakBefore(first.start)
                if (br == null) {
                    newline = ""
                    indent = ""
                    step = ""
                } else {
                    newline = br
                    indent = lineIndent(first.start)!!
                    step = indent.removePrefix(rootIndent).ifEmpty { indent }
                }
            }
        }

        /** The line break ending the line before [at]'s, when only white space stands before [at] on its line; else null. */
        private fun breakBefore(at: Int): String? {
            val br = at - (lineIndent(at) ?: return null).length - 1
            if (br < 0) return null
            return if (s[br] == '\n' && br > 0 && s[br - 1] == '\r') "\r\n" else s[br].toString()
        }

        /** The white space from the start of the line to [at]; null when anything else stands before it on its line. */
        private fun lineIndent(at: Int): String? {
            var j = at
            while (j > 0 && (s[j - 1] == ' ' || s[j - 1] == '\t')) j--
            return if (j == 0 || s[j - 1] == '\n' || s[j - 1] == '\r') s.substring(j, at) else null
        }

        /** [e]'s name, less the root's own prefix. */
        private fun own(e: Element) = e.qName.removePrefix(prefix)

        /** The root's children named [name] under its own prefix or none, in any case. */
        private fun named(name: String) = root.children.filter { own(it).equals(name, ignoreCase = true) }

        /** [xml], its element names under the root's prefix. */
        private fun prefixed(xml: String) = if (prefix.isEmpty()) xml else TAG.replace(xml) { it.value + prefix }

        /** Element [name] holding [value]: the first of that name replaced unless it says so already, the others removed; else added. */
        fun set(name: String, value: String) {
            val xml = prefixed("<$name>${ComicInfoWriter.escape(value, attribute = false)}</$name>")
            replaceOrAdd(name, xml) { it.qName == prefix + name && s.substring(it.tagEnd, it.closeStart).trim() == value }
        }

        /** Element [name] holding [value] where the file has none with a value: an empty one of that name filled, else added. */
        fun fill(name: String, value: String) {
            val schema = ComicInfoWriter.ORDER.getOrNull(ComicInfoWriter.rank(name)) ?: name
            val xml = prefixed("<$schema>${ComicInfoWriter.escape(value, attribute = false)}</$schema>")
            val empty = named(name).firstOrNull()
            if (empty != null) edits += Edit(empty.start, empty.end, xml) else added += ComicInfoWriter.rank(name) to xml
        }

        /** `<Pages>` of [pages], indented as the one it replaces, its start tag's attributes kept. */
        fun setPages(pages: List<ComicInfo.Page>) {
            val old = named("Pages").firstOrNull()
            val own = old?.let { lineIndent(it.start) } ?: indent
            var pageBreak = newline
            var pageStep = step
            if (old != null && old.firstChild >= 0) {
                val br = breakBefore(old.firstChild)
                if (br == null) {
                    pageBreak = ""
                    pageStep = ""
                } else {
                    pageBreak = br
                    pageStep = lineIndent(old.firstChild)!!.removePrefix(own)
                }
            }
            var xml = ComicInfoWriter.pagesXml(pages, if (pageBreak.isEmpty()) "" else own, pageStep, pageBreak)
            if (old == null || old.attributes.isEmpty()) {
                xml = prefixed(xml)
            } else {
                val tag = s.substring(old.start, old.tagEnd).removeSuffix(">").removeSuffix("/").trimEnd()
                xml = if (xml == "<Pages />") "$tag />" else tag + ">" + prefixed(xml.removePrefix("<Pages>").removeSuffix("</Pages>")) + "</${old.qName}>"
            }
            val current = old?.let { s.substring(it.start, it.end) }
            replaceOrAdd("Pages", xml) { it === old && current == xml }
        }

        /** The element of [emanata], in place of the first Emanata element found by its namespace (others removed), else last. */
        fun setEmanata(emanata: EmanataData) {
            val ours = root.children.filter { e ->
                localName(e.qName) == EmanataData.ELEMENT &&
                    (e.qName.substringBefore(':', "").let { p -> if (p.isEmpty()) "xmlns" else "xmlns:$p" }).let { decl -> e.attribute(decl) ?: root.attribute(decl) } == EmanataData.NAMESPACE
            }
            val first = ours.firstOrNull()
            val xml = emanata.xml(first?.let { lineIndent(it.start) } ?: indent, step, newline)
            if (first == null) {
                added += Int.MAX_VALUE to xml
                return
            }
            if (s.substring(first.start, first.end) != xml) edits += Edit(first.start, first.end, xml)
            for (e in ours.drop(1)) remove(e)
        }

        private fun replaceOrAdd(name: String, xml: String, same: (Element) -> Boolean) {
            val all = named(name)
            val first = all.firstOrNull()
            if (first == null) {
                added += ComicInfoWriter.rank(name) to xml
                return
            }
            if (!same(first)) edits += Edit(first.start, first.end, xml)
            for (e in all.drop(1)) remove(e)
        }

        /** Removes [e] with the white space before it, from its line break when on a line of its own. */
        private fun remove(e: Element) {
            removed += e
            var from = e.start
            while (from > 0 && s[from - 1].isWhitespace()) from--
            val br = (from until e.start).lastOrNull { s[it] == '\n' || s[it] == '\r' }
            val start = when {
                br == null -> from
                s[br] == '\n' && br > from && s[br - 1] == '\r' -> br - 1
                else -> br
            }
            edits += Edit(start, e.end, "")
        }

        fun result(): String {
            insertAdded()
            if (edits.isEmpty()) return s
            edits.sortWith(compareBy<Edit> { it.start }.thenBy { it.end })
            val out = StringBuilder(s.length + 1024)
            var at = 0
            for (e in edits) {
                check(e.start >= at) { "Overlapping edits" }
                out.append(s, at, e.start).append(e.text)
                at = e.end
            }
            return out.append(s, at, s.length).toString()
        }

        /** Places what is added: each schema element after the last child of lower rank, else first; ours after every child. */
        private fun insertAdded() {
            if (added.isEmpty()) return
            val kept = root.children.filter { it !in removed }
            if (kept.isEmpty()) {
                val inner = added.sortedBy { it.first }.joinToString("") { newline + indent + it.second } + newline + (lineIndent(root.start) ?: "")
                if (root.selfClosing) {
                    val tag = s.substring(root.start, root.tagEnd).removeSuffix(">").removeSuffix("/").trimEnd()
                    edits += Edit(root.start, root.end, "$tag>$inner</${root.qName}>")
                } else {
                    // After the last of what the root holds (comments, text), else in place of its white space.
                    var at = root.closeStart
                    while (at > root.tagEnd && s[at - 1].isWhitespace()) at--
                    edits += when {
                        at == root.tagEnd -> Edit(root.tagEnd, root.closeStart, inner)
                        at == root.closeStart -> Edit(at, at, inner)
                        else -> Edit(at, at, inner.removeSuffix(newline + (lineIndent(root.start) ?: "")))
                    }
                }
                return
            }
            val byAnchor = LinkedHashMap<Element?, MutableList<Pair<Int, String>>>()
            for (a in added.sortedBy { it.first }) {
                val anchor = if (a.first == Int.MAX_VALUE) kept.last()
                else kept.lastOrNull { ComicInfoWriter.rank(own(it)).let { r -> r < ComicInfoWriter.ORDER.size && r < a.first } }
                byAnchor.getOrPut(anchor) { ArrayList() } += a
            }
            for ((anchor, items) in byAnchor) {
                if (anchor != null) {
                    edits += Edit(anchor.end, anchor.end, items.joinToString("") { newline + indent + it.second })
                } else {
                    val first = kept.first()
                    edits += Edit(first.start, first.start, items.joinToString("") { it.second + newline + indent })
                }
            }
        }
    }
}
