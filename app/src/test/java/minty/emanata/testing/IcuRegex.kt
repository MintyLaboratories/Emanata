package minty.emanata.testing

/**
 * Regex syntax the JVM's engine takes but Android's ICU-based one may refuse, so JVM tests never
 * see it fail: a `{` or `}` not part of a `{n}`, `{n,}` or `{n,m}` quantifier (ICU wants both
 * quoted; inside a class they are flagged too, quoting being harmless there), Java-only classes
 * (`\p{javaLowerCase}`) and embedded flags ICU lacks (only `i`, `m`, `s`, `x` and `w`).
 */
object IcuRegex {
    private val QUANTIFIER = Regex("\\{\\d+(,\\d*)?\\}")
    private const val ICU_FLAGS = "imsxw-"

    /** What in [pattern] ICU may refuse, each with its index; empty when nothing. */
    fun problems(pattern: String): List<String> {
        val out = ArrayList<String>()
        var classes = 0
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\\' -> {
                    if (pattern.startsWith("Q", i + 1)) {
                        val end = pattern.indexOf("\\E", i + 2)
                        i = if (end < 0) pattern.length else end + 2
                        continue
                    }
                    if (pattern.regionMatches(i + 1, "p{java", 0, 6) || pattern.regionMatches(i + 1, "P{java", 0, 6)) out += "Java-only class at $i"
                    // `\p{…}`, `\N{…}`, `\x{…}`: the braces belong to the escape.
                    val close = if ((pattern.getOrNull(i + 1) ?: ' ') in "pPNx" && pattern.getOrNull(i + 2) == '{') pattern.indexOf('}', i + 3) else -1
                    i = if (close >= 0) close + 1 else i + 2
                    continue
                }
                c == '[' -> classes++
                c == ']' && classes > 0 -> classes--
                (c == '{' || c == '}') && classes > 0 -> out += "unquoted $c in a class at $i"
                c == '{' -> {
                    val q = QUANTIFIER.find(pattern, i)?.takeIf { it.range.first == i }
                    if (q != null) {
                        i = q.range.last + 1
                        continue
                    }
                    out += "unquoted { at $i"
                }
                c == '}' -> out += "unquoted } at $i"
                c == '(' && pattern.startsWith("(?", i) -> {
                    val flags = pattern.drop(i + 2).takeWhile { it.isLetter() || it == '-' }
                    val end = pattern.getOrNull(i + 2 + flags.length)
                    if (flags.isNotEmpty() && (end == ':' || end == ')') && flags.any { it !in ICU_FLAGS }) out += "flags ICU lacks at $i: $flags"
                }
            }
            i++
        }
        return out
    }
}
