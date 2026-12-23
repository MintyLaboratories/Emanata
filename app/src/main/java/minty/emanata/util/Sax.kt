package minty.emanata.util

import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

/** Reads XML by SAX, never fetching anything a document points to. */
object Sax {
    /**
     * Parses [source] into [handler]. With [namespaces] names are checked against namespaces, a
     * prefix not declared failing the parse, and `xmlns` attributes come only as
     * `startPrefixMapping`; without, names come as written and `xmlns` attributes with the rest.
     * Always set, as platforms differ: Android's parser starts with namespaces on, the JDK's off.
     * Without [doctype], a document that declares one, as entities that expand without end need, fails.
     */
    fun parse(source: InputSource, handler: DefaultHandler, namespaces: Boolean, doctype: Boolean = true) {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = namespaces
        for (feature in listOf(
            "http://xml.org/sax/features/external-general-entities",
            "http://xml.org/sax/features/external-parameter-entities",
            "http://apache.org/xml/features/nonvalidating/load-external-dtd"
        )) runCatching { factory.setFeature(feature, false) }
        val reader = factory.newSAXParser().xmlReader
        reader.contentHandler = handler
        if (!doctype) {
            reader.setProperty("http://xml.org/sax/properties/lexical-handler", object : DefaultHandler2() {
                override fun startDTD(name: String?, publicId: String?, systemId: String?) = throw SAXException("A document type is not read")
            })
        }
        reader.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        reader.parse(source)
    }
}
