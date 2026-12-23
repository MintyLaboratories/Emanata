package minty.emanata.testing

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** One text of a resource file: its forms by plural category, a plain string's under [OTHER] alone; one not [formatted] shows its "%" as they are. */
data class Text(val name: String, val plural: Boolean, val translatable: Boolean, val forms: Map<String, String>, val formatted: Boolean = true) {
    companion object {
        const val OTHER = "other"
    }
}

/** The texts of a `values` folder; [arrays]: the names of its string arrays that hold text of their own. */
data class Texts(val all: Map<String, Text>, val arrays: List<String>) {
    companion object {
        fun of(folder: File): Texts {
            val files = folder.listFiles { f -> f.name.endsWith(".xml") }.orEmpty().sorted()
            return of(files.flatMap { elements(DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement) })
        }

        fun of(xml: String): Texts =
            of(elements(DocumentBuilderFactory.newInstance().newDocumentBuilder().parse("<resources>$xml</resources>".byteInputStream()).documentElement))

        private fun of(entries: List<Element>): Texts {
            val all = LinkedHashMap<String, Text>()
            val arrays = ArrayList<String>()
            for (e in entries) {
                val name = e.getAttribute("name")
                val translatable = e.getAttribute("translatable") != "false"
                when (e.tagName) {
                    "string" -> all[name] = Text(name, false, translatable, mapOf(Text.OTHER to inner(e)), e.getAttribute("formatted") != "false")
                    "plurals" -> all[name] = Text(name, true, translatable, elements(e).associate { it.getAttribute("quantity") to inner(it) })
                    "string-array" -> if (translatable && elements(e).any { inner(it).isNotEmpty() && !inner(it).startsWith("@string/") }) arrays += name
                }
            }
            return Texts(all, arrays)
        }

        private fun elements(e: Element): List<Element> = (0 until e.childNodes.length).map(e.childNodes::item).filterIsInstance<Element>()

        /** What [e] holds, its markup written out. */
        private fun inner(e: Element): String = buildString {
            for (i in 0 until e.childNodes.length) when (val n: Node = e.childNodes.item(i)) {
                is Element -> append("<${n.tagName}>").append(inner(n)).append("</${n.tagName}>")
                else -> if (n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE) append(n.nodeValue)
            }
        }
    }
}

/**
 * Checks a language's texts against the English: none missing or left over, each with the placeholders
 * and markup of the original, and a plural with every form the language's whole numbers take.
 */
object TranslationCheck {
    /** Everything [java.util.Formatter] reads as a placeholder, and TextUtils.expandTemplate's `^1`. */
    private val PLACEHOLDER = Regex("""%(\d+\$)?[-#+ 0,(]*\d*(\.\d+)?[a-zA-Z%]|\^\d""")
    private val TAG = Regex("""</?[a-zA-Z][^<>]*>""")

    private fun found(regex: Regex, text: String): List<String> = regex.findAll(text).map { it.value }.sorted().toList()

    /**
     * What is wrong with [translated] as [english] in a language whose whole numbers fall into [forms]: each plural
     * category to whether it stands for one number only. A [partial] one may lack texts: they show in English.
     */
    fun problems(english: Texts, translated: Texts, forms: Map<String, Boolean>, partial: Boolean = false): List<String> {
        val out = ArrayList<String>()
        for (array in translated.arrays) out += "$array: an array, whose texts are strings of their own"
        for (name in translated.all.keys - english.all.keys) out += "$name: no such text in English"
        for (original in english.all.values) {
            val text = translated.all[original.name]
            when {
                !original.translatable -> if (text != null) out += "${original.name}: not to be translated"
                text == null -> if (!partial) out += "${original.name}: missing"
                text.plural != original.plural -> out += "${original.name}: ${if (original.plural) "a plural" else "one text"} in English"
                original.plural -> out += plural(original, text, forms)
                else -> text(original.forms.getValue(Text.OTHER), text.forms.getValue(Text.OTHER), original.formatted)?.let { out += "${original.name}: $it" }
            }
        }
        return out
    }

    private fun plural(original: Text, text: Text, forms: Map<String, Boolean>): List<String> {
        val out = ArrayList<String>()
        for (form in forms.keys + Text.OTHER - text.forms.keys) out += "${original.name}: lacks the form \"$form\""
        for ((form, value) in text.forms) {
            val problem = text(original.forms.getValue(Text.OTHER), value) ?: continue
            // A form for a single number may leave it out where the English does: "1 file" is not "21 files".
            if (forms[form] == true && original.forms.values.any { text(it, value) == null }) continue
            out += "${original.name}, $form: $problem"
        }
        return out
    }

    /** Why [text] cannot stand for [original], which holds placeholders only when [formatted]; null when it can. */
    fun text(original: String, text: String, formatted: Boolean = true): String? {
        val wanted = if (formatted) found(PLACEHOLDER, original) else emptyList()
        val has = if (formatted) found(PLACEHOLDER, text) else emptyList()
        val tags = found(TAG, original)
        val hasTags = found(TAG, text)
        return when {
            text.isBlank() -> if (original.isBlank()) null else "empty"
            wanted != has -> "placeholders $has, not $wanted"
            tags != hasTags -> "markup $hasTags, not $tags"
            wanted.isNotEmpty() && '%' in text.replace(PLACEHOLDER, "") -> "a lone %"
            !quoted(text) && Regex("""(?<!\\)'""").containsMatchIn(text) -> "an apostrophe without \\"
            else -> null
        }
    }

    private fun quoted(text: String) = text.length > 1 && text.startsWith('"') && text.endsWith('"')
}
