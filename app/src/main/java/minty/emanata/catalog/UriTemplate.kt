package minty.emanata.catalog

import okhttp3.HttpUrl

/**
 * Addresses with variables in braces, as catalogs write them for searches and pages: `{name}`,
 * and of RFC 6570 `{?a,b}` and `{&a,b}` for a query. Variables without a value are left out.
 */
object UriTemplate {
    private val PART = Regex("\\{([?&]?)([^\\{\\}]*)\\}")

    /** [template] with each variable [values] names in place, percent-encoded. */
    fun fill(template: String, values: Map<String, String>): String {
        val out = StringBuilder()
        var at = 0
        for (m in PART.findAll(template)) {
            out.append(template, at, m.range.first)
            at = m.range.last + 1
            val (kind, names) = m.destructured
            // A name may say it is optional ("startPage?"), or how much of it to take (":3", "*").
            val given = names.split(',').map { it.trim().trimEnd('?', '*').substringBefore(':') to it }.mapNotNull { (name, _) -> values[name]?.let { name to encode(it) } }
            if (kind.isEmpty()) {
                out.append(given.joinToString(",") { it.second })
            } else if (given.isNotEmpty()) {
                val first = if (kind == "?" && '?' !in out) "?" else "&"
                out.append(given.joinToString("&", prefix = first) { (name, value) -> "$name=$value" })
            }
        }
        return out.append(template, at, template.length).toString()
    }

    /** [template], relative to [base], as an absolute address, its variables as they were; null when it is no web address. */
    fun resolve(base: HttpUrl, template: String): String? {
        // Some servers write the braces encoded.
        val plain = template.replace("%7B", "{", ignoreCase = true).replace("%7D", "}", ignoreCase = true)
        val parts = PART.findAll(plain).map { it.value }.toList()
        var mark = "zq"
        while (mark in plain) mark += "q"
        var i = 0
        val marked = PART.replace(plain) { "$mark${i++}x" }
        var out = base.resolve(marked)?.toString() ?: return null
        parts.forEachIndexed { n, part -> out = out.replace("$mark${n}x", part) }
        return out
    }

    /** [template] with the variables in [names] as they were, and any other left out. */
    fun only(template: String, names: Set<String>): String = PART.replace(template) { m -> if (m.value.removeSurrounding("{", "}") in names) m.value else "" }

    /** [text] percent-encoded but for what an address may always hold as it is. */
    fun encode(text: String): String = text.toByteArray(Charsets.UTF_8).joinToString("") { b ->
        val c = (b.toInt() and 0xFF).toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~") "$c" else "%%%02X".format(c.code)
    }
}
