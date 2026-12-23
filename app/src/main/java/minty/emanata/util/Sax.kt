package minty.emanata.util

import org.xml.sax.InputSource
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
     */
    fun parse(source: InputSource, handler: DefaultHandler, namespaces: Boolean) {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = namespaces
        for (feature in listOf(
            "http://xml.org/sax/features/external-general-entities",
            "http://xml.org/sax/features/external-parameter-entities",
            "http://apache.org/xml/features/nonvalidating/load-external-dtd"
        )) runCatching { factory.setFeature(feature, false) }
        val reader = factory.newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        reader.parse(source)
    }
}
