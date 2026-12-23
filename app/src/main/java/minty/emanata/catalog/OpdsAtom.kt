package minty.emanata.catalog

import minty.emanata.util.Sax
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.io.InputStream

/**
 * Reads OPDS 1.2: Atom feeds and entries, with the links OPDS-PSE adds for a book's pages. No
 * document type is read, so no entity of its own expands, and no more is kept of a feed than
 * [Opds] allows: entries past the limit are left out.
 */
object OpdsAtom {
    private const val ATOM = "http://www.w3.org/2005/Atom"
    private const val CATALOG = "http://opds-spec.org/2010/catalog"
    private const val PSE = "http://vaemendis.net/opds-pse/ns"
    private const val THREAD = "http://purl.org/syndication/thread/1.0"
    private const val SEARCH = "http://a9.com/-/spec/opensearch/1.1/"
    private const val XML = "http://www.w3.org/XML/1998/namespace"

    /** The feed or entry [input] holds; fails with [NotOpds] when it is another kind of document. */
    fun read(input: InputStream): OpdsFeed {
        val handler = Handler()
        try {
            parse(input, handler)
        } catch (e: Unreadable) {
            // Not even its first element was one: a web page, mostly.
            throw if (handler.started) e else NotOpds()
        }
        return handler.feed()
    }

    /** What an OpenSearch description in [input] gives as the address to search feeds at, a template; null when it has none. */
    fun searchTemplate(input: InputStream): String? {
        val found = ArrayList<Pair<String, String>>()
        parse(input, object : DefaultHandler() {
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                if (localName != "Url" || found.size >= Opds.MAX_LINKS) return
                val template = attributes.getValue("template")?.takeIf { it.length <= Opds.MAX_ADDRESS } ?: return
                found += attributes.getValue("type").orEmpty().lowercase() to template
            }
        })
        return (found.firstOrNull { "opds-catalog" in it.first } ?: found.firstOrNull { it.first.startsWith("application/atom+xml") || it.first.startsWith("application/opds+json") })?.second
    }

    private fun parse(input: InputStream, handler: DefaultHandler) {
        // What the network failed with, which the parser would wrap or lose.
        var broken: IOException? = null
        val heard = object : InputStream() {
            override fun read(): Int = hearing { input.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int = hearing { input.read(b, off, len) }

            private inline fun hearing(read: () -> Int): Int = try {
                read()
            } catch (e: IOException) {
                broken = e
                throw e
            }
        }
        try {
            Sax.parse(InputSource(heard), handler, namespaces = true, doctype = false)
        } catch (e: SAXException) {
            throw broken ?: (e.exception as? NotOpds) ?: Unreadable(e)
        } catch (e: IOException) {
            throw broken ?: Unreadable(e)
        }
    }

    private class Unreadable(cause: Exception) : IOException("Unreadable feed", cause)

    private class EntryBuilder {
        val texts = HashMap<String, String>()
        val links = ArrayList<OpdsLink>()

        fun build() = OpdsEntry(texts["id"]?.takeIf { it.isNotEmpty() }, texts["title"].orEmpty(), Opds.timeOf(texts["updated"]), links)
    }

    private class Handler : DefaultHandler() {
        private var depth = 0

        /** True once the document's first element was read, and is a feed's or an entry's. */
        var started = false
            private set
        private var single = false
        private var base: String? = null
        private var total = -1L

        /** The feed's own texts and links. */
        private val top = EntryBuilder()
        private val entries = ArrayList<OpdsEntry>()

        /** The entry being read, and how deep it lies. */
        private var entry: EntryBuilder? = null
        private var entryDepth = 0

        /** The text being read, for [textName] of [textOf], its element at [textDepth]. */
        private var text: StringBuilder? = null
        private var textName = ""
        private var textOf: EntryBuilder? = null
        private var textDepth = 0

        fun feed(): OpdsFeed {
            val found = if (single) listOf(top.build()) else entries
            return OpdsFeed(top.texts["title"], if (single) emptyList() else top.links, listOf(OpdsSection(null, emptyList(), found)), total, base, single)
        }

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            depth++
            if (depth == 1) {
                if (uri != ATOM || (localName != "feed" && localName != "entry")) throw SAXException(NotOpds())
                started = true
                single = localName == "entry"
                base = attributes.getValue(XML, "base")
                return
            }
            if (text != null) return
            if (uri == ATOM && localName == "entry" && depth == 2 && !single) {
                entry = EntryBuilder()
                entryDepth = depth
                return
            }
            val inside = entry
            val holder = when {
                inside != null && depth == entryDepth + 1 -> inside
                inside == null && depth == 2 -> top
                else -> return
            }
            when {
                uri == ATOM && localName == "link" -> if (holder.links.size < Opds.MAX_LINKS) linkOf(attributes)?.let { holder.links += it }
                uri == ATOM && localName in TEXTS -> readText(localName, holder)
                uri == SEARCH && localName == "totalResults" && holder === top -> readText(localName, holder)
            }
        }

        private fun readText(name: String, holder: EntryBuilder) {
            text = StringBuilder()
            textName = name
            textOf = holder
            textDepth = depth
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            text?.let { it.append(ch, start, minOf(length, Opds.MAX_TEXT - it.length)) }
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            if (text != null && depth == textDepth) {
                val read = text.toString().trim()
                if (textName == "totalResults") total = read.toLongOrNull()?.takeIf { it >= 0 } ?: -1 else textOf!!.texts.putIfAbsent(textName, read)
                text = null
            } else if (entry != null && depth == entryDepth) {
                if (entries.size < Opds.MAX_ENTRIES) entries += entry!!.build()
                entry = null
            }
            depth--
        }

        private fun linkOf(a: Attributes): OpdsLink? {
            val href = a.getValue("href")?.trim()?.takeIf { it.isNotEmpty() && it.length <= Opds.MAX_ADDRESS } ?: return null
            fun number(uri: String, name: String) = a.getValue(uri, name)?.trim()?.toIntOrNull()
            return OpdsLink(
                href, a.getValue("rel").orEmpty().ifBlank { "alternate" }.trim().split(' ').filter { it.isNotEmpty() },
                a.getValue("type").orEmpty().trim().lowercase(), a.getValue("title")?.take(Opds.MAX_TEXT),
                count = number(PSE, "count") ?: number(THREAD, "count") ?: -1,
                length = a.getValue("length")?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: -1,
                templated = '{' in href,
                group = a.getValue(CATALOG, "facetGroup")?.take(Opds.MAX_TEXT),
                active = a.getValue(CATALOG, "activeFacet")?.trim() == "true"
            )
        }

        private companion object {
            val TEXTS = setOf("title", "id", "updated")
        }
    }
}
