package minty.emanata.testing

import javax.xml.parsers.SAXParser
import javax.xml.parsers.SAXParserFactory

/** The JDK's own SAX parser, whatever factory a test put in place. */
private fun jdkFactory(): SAXParserFactory =
    SAXParserFactory.newInstance("com.sun.org.apache.xerces.internal.jaxp.SAXParserFactoryImpl", null)

/**
 * SAX parsers that start as Android's do: they check names against namespaces and hide `xmlns`
 * attributes from handlers, unless the caller turns that off.
 */
open class AndroidSax : SAXParserFactory() {
    private val jdk = jdkFactory()
    private var aware = true

    override fun setNamespaceAware(awareness: Boolean) {
        aware = awareness
    }

    override fun isNamespaceAware(): Boolean = aware

    override fun newSAXParser(): SAXParser = jdk.also { it.isNamespaceAware = isNamespaceAware }.newSAXParser()

    override fun setFeature(name: String, value: Boolean) = jdk.setFeature(name, value)

    override fun getFeature(name: String): Boolean = jdk.getFeature(name)
}

/** SAX parsers that check names against namespaces whatever the caller asks. */
class AwareSax : AndroidSax() {
    override fun isNamespaceAware(): Boolean = true
}

/** The SAX parsers app code may meet; each test sees one, as `SAXParserFactory.newInstance()` gives it. */
enum class SaxMode(private val factory: Class<out SAXParserFactory>?) {
    /** The JDK's: names not checked against namespaces unless asked. */
    JDK(null),
    ANDROID(AndroidSax::class.java),
    ALWAYS_AWARE(AwareSax::class.java);

    /** Runs [block] with this mode's parsers. */
    fun <T> use(block: () -> T): T {
        val before = System.getProperty(PROPERTY)
        if (factory == null) System.clearProperty(PROPERTY) else System.setProperty(PROPERTY, factory.name)
        try {
            return block()
        } finally {
            if (before == null) System.clearProperty(PROPERTY) else System.setProperty(PROPERTY, before)
        }
    }

    private companion object {
        const val PROPERTY = "javax.xml.parsers.SAXParserFactory"
    }
}
